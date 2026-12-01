package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR;
import org.lwjgl.vulkan.VkAccelerationStructureInstanceKHR;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRRayTracingPositionFetch.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR;
import static org.lwjgl.vulkan.VK12.*;

final class VulkanEntityTriangleScene implements AutoCloseable {
	static final int INPUT_BINDING = 11;
	private static final int MAX_TRIANGLES = 16384;
	private static final int RANGE_BYTES = 4 * Integer.BYTES;
	private static final int VERTEX_STRIDE = 3 * Float.BYTES;
	static final int INPUT_BYTES = RANGE_BYTES + MAX_TRIANGLES * 3 * VERTEX_STRIDE;
	private static final int BUILD_INPUT = VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
	private static final int AS_BUILD = VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
	private static final int AS_READ = VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR;
	private static final int AS_WRITE = VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR;

	private final VulkanRaySceneResources resources;
	private final VulkanRaySceneResources.Buffer input;
	private final VulkanRaySceneResources.Buffer instances;
	private final VulkanRaySceneResources.BuildTarget bottom;
	private final VulkanRaySceneResources.BuildTarget top;

	VulkanEntityTriangleScene(VkDevice device, MemoryStack stack) {
		this.resources = new VulkanRaySceneResources(device);
		try {
			this.input = resources.buffer(INPUT_BYTES,
				BUILD_INPUT | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT, false);
			this.instances = resources.buffer(VkAccelerationStructureInstanceKHR.SIZEOF, BUILD_INPUT, true);
			int alignment = VulkanRaySceneResources.scratchAlignment(device.getPhysicalDevice(), stack);
			this.bottom = resources.allocateAcceleration(bottomLevel(stack).get(0), MAX_TRIANGLES, alignment, resources, stack);
			var instance = VkAccelerationStructureInstanceKHR.create(MemoryUtil.memAddress(resources.map(instances, stack)));
			instance.transform().matrix(stack.floats(1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0));
			instance.instanceCustomIndex(0).mask(1).instanceShaderBindingTableRecordOffset(0)
				.flags(0).accelerationStructureReference(bottom.acceleration().address());
			vkUnmapMemory(device, instances.memory());
			this.top = resources.allocateAcceleration(resources.topLevel(instances, stack).get(0), 1, alignment, resources, stack);
		} catch (RuntimeException | Error failure) {
			resources.close();
			throw failure;
		}
	}

	private VkAccelerationStructureBuildGeometryInfoKHR.Buffer bottomLevel(MemoryStack stack) {
		var geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
		var triangles = geometry.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
			.geometry().triangles().sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
			.vertexStride(VERTEX_STRIDE).maxVertex(MAX_TRIANGLES * 3 - 1).indexType(VK_INDEX_TYPE_NONE_KHR);
		triangles.vertexData().deviceAddress(input.address() + RANGE_BYTES);
		return resources.buildInfo(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
			VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR
				| VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR, geometry, stack);
	}

	long record(VkCommandBuffer command, VulkanGpuBuffer source, MemoryStack stack) {
		int shaders = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
		resources.barrier(command, VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT | shaders | AS_BUILD,
			VK_PIPELINE_STAGE_TRANSFER_BIT | AS_BUILD,
			VK_ACCESS_SHADER_WRITE_BIT | AS_READ | AS_WRITE, VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT | AS_READ | AS_WRITE);
		vkCmdCopyBuffer(command, source.vkBuffer(), input.handle(), VkBufferCopy.calloc(1, stack).size(INPUT_BYTES));
		resources.barrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_HOST_BIT, AS_BUILD,
			VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_HOST_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
		resources.recordBuild(command, bottomLevel(stack), bottom, MAX_TRIANGLES, input.address(), stack);
		resources.barrier(command, AS_BUILD, AS_BUILD, AS_WRITE, AS_READ);
		resources.recordBuild(command, resources.topLevel(instances, stack), top, 1, 0, stack);
		resources.barrier(command, AS_BUILD, shaders, AS_WRITE, AS_READ);
		return top.acceleration().handle();
	}

	@Override
	public void close() {
		resources.close();
	}
}
