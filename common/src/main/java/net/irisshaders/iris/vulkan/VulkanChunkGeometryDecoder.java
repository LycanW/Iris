package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

import static net.irisshaders.iris.vulkan.VulkanChecks.check;
import static org.lwjgl.vulkan.KHRPushDescriptor.*;
import static org.lwjgl.vulkan.VK10.*;

final class VulkanChunkGeometryDecoder implements AutoCloseable {
	private static final int WORK_GROUP_SIZE = 64;
	private final VkDevice device;
	private final long storageAlignment;
	private final long storageLimit;
	private long descriptorLayout;
	private long pipelineLayout;
	private long pipeline;

	VulkanChunkGeometryDecoder(VkDevice device) {
		this.device = device;
		try (var stack = MemoryStack.stackPush()) {
			var properties = VkPhysicalDeviceProperties.calloc(stack);
			vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), properties);
			this.storageAlignment = properties.limits().minStorageBufferOffsetAlignment();
			this.storageLimit = Integer.toUnsignedLong(properties.limits().maxStorageBufferRange());
			var handle = stack.mallocLong(1);
			var bindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
			for (int i = 0; i < bindings.capacity(); ++i) {
				bindings.get(i).binding(i).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
					.stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			}
			var descriptor = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
				.flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings);
			check(vkCreateDescriptorSetLayout(device, descriptor, null, handle), "create ray terrain decoder descriptors");
			this.descriptorLayout = handle.get(0);

			var params = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(8 * Integer.BYTES);
			var layout = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
				.pSetLayouts(stack.longs(this.descriptorLayout)).pPushConstantRanges(params);
			check(vkCreatePipelineLayout(device, layout, null, handle), "create ray terrain decoder layout");
			this.pipelineLayout = handle.get(0);

			try (var compiler = new VulkanShaderCompiler()) {
				var code = compiler.compile("ray_query/decode_chunk.comp", PatchShaderType.COMPUTE, source());
				try {
					var moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
					check(vkCreateShaderModule(device, moduleInfo, null, handle), "create ray terrain decoder shader");
					long shader = handle.get(0);
					try {
						var info = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(this.pipelineLayout);
						info.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shader).pName(stack.UTF8("main"));
						check(vkCreateComputePipelines(device, VulkanCommandBridge.pipelineCache(), info, null, handle),
							"create ray terrain decoder pipeline");
						this.pipeline = handle.get(0);
					} finally {
						vkDestroyShaderModule(device, shader, null);
					}
				} finally {
					MemoryUtil.memFree(code);
				}
			}
		} catch (RuntimeException | Error failure) {
			this.close();
			throw failure;
		}
	}

	private static String source() {
		try (var resource = VulkanChunkGeometryDecoder.class.getResourceAsStream("/assets/iris/shaders/ray_query/decode_chunk.comp")) {
			if (resource == null) throw new IllegalStateException("missing chunk geometry decoder shader");
			return new String(resource.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException failure) {
			throw new UncheckedIOException(failure);
		}
	}

	int bind(VkCommandBuffer command, GpuBufferSlice source, VulkanRaySceneResources.Buffer vertices,
			 VulkanRaySceneResources.Buffer materials, MemoryStack stack) {
		long offset = source.offset() & -this.storageAlignment;
		long prefix = source.offset() - offset;
		long length = prefix + source.length();
		if (length > this.storageLimit) throw new IllegalArgumentException("Sodium terrain slice exceeds Vulkan storage buffer range");
		var input = VkDescriptorBufferInfo.calloc(1, stack).buffer(((VulkanGpuBuffer) source.buffer()).vkBuffer())
			.offset(offset).range(length);
		var output = VkDescriptorBufferInfo.calloc(1, stack).buffer(vertices.handle()).range(vertices.size());
		var material = VkDescriptorBufferInfo.calloc(1, stack).buffer(materials.handle()).range(materials.size());
		var writes = VkWriteDescriptorSet.calloc(3, stack);
		writes.get(0).sType$Default().dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
			.pBufferInfo(input);
		writes.get(1).sType$Default().dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
			.pBufferInfo(output);
		writes.get(2).sType$Default().dstBinding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
			.pBufferInfo(material);
		vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeline);
		vkCmdPushDescriptorSetKHR(command, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipelineLayout, 0, writes);
		return Math.toIntExact(prefix / Integer.BYTES);
	}

	void decode(VkCommandBuffer command, int sourceWord, int destinationVertex, int vertexCount,
				int vertexStrideWords, int materialVertex, int blockIdWord, int midBlockWord,
				boolean translucent, MemoryStack stack) {
		vkCmdPushConstants(command, this.pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
			stack.ints(sourceWord, destinationVertex, vertexCount, vertexStrideWords, materialVertex,
				blockIdWord, midBlockWord, translucent ? 1 : 0));
		vkCmdDispatch(command, (vertexCount + WORK_GROUP_SIZE - 1) / WORK_GROUP_SIZE, 1, 1);
	}

	@Override
	public void close() {
		if (this.pipeline != 0) vkDestroyPipeline(this.device, this.pipeline, null);
		if (this.pipelineLayout != 0) vkDestroyPipelineLayout(this.device, this.pipelineLayout, null);
		if (this.descriptorLayout != 0) vkDestroyDescriptorSetLayout(this.device, this.descriptorLayout, null);
	}
}
