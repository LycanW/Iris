package net.irisshaders.iris.vulkan;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

import static net.irisshaders.iris.vulkan.VulkanChecks.check;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK12.*;

final class VulkanRaySceneResources implements AutoCloseable {
	record Buffer(long handle, long memory, long size, long address) { }
	record Acceleration(long handle, long address) { }

	record BuildTarget(Acceleration acceleration, long scratchAddress) { }
	private final VkDevice device;
	private final VkPhysicalDevice physical;
	private final ArrayDeque<Runnable> cleanup = new ArrayDeque<>();

	VulkanRaySceneResources(VkDevice device) {
		this.device = device;
		this.physical = device.getPhysicalDevice();
	}

	Buffer buffer(long bytes, int usage, boolean hostVisible) {
		try (var stack = MemoryStack.stackPush()) {
			var create = VkBufferCreateInfo.calloc(stack).sType$Default().size(bytes)
				.usage(usage | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
				.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
			var value = stack.mallocLong(1);
			check(vkCreateBuffer(device, create, null, value), "create buffer");
			long handle = value.get(0);
			long allocation = 0;
			try {
				var requirements = VkMemoryRequirements.calloc(stack);
				vkGetBufferMemoryRequirements(device, handle, requirements);
				var memory = VkPhysicalDeviceMemoryProperties.calloc(stack);
				vkGetPhysicalDeviceMemoryProperties(physical, memory);
				int memoryType = -1;
				int required = hostVisible
					? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
					: VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
				for (int i = 0; i < memory.memoryTypeCount(); i++) {
					if ((requirements.memoryTypeBits() & (1 << i)) != 0 &&
						(memory.memoryTypes(i).propertyFlags() & required) == required) {
						memoryType = i;
						break;
					}
				}
				if (memoryType < 0) throw new IllegalStateException("no matching memory type");
				var allocate = VkMemoryAllocateInfo.calloc(stack).sType$Default()
					.allocationSize(requirements.size()).memoryTypeIndex(memoryType);
				var flags = VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default()
					.flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
				allocate.pNext(flags.address());
				check(vkAllocateMemory(device, allocate, null, value), "allocate memory");
				allocation = value.get(0);
				check(vkBindBufferMemory(device, handle, allocation, 0), "bind memory");
				long address = vkGetBufferDeviceAddress(device,
					VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(handle));
				if (address == 0) throw new IllegalStateException("zero buffer address");
				long allocationHandle = allocation;
				cleanup.push(() -> {
					vkDestroyBuffer(device, handle, null);
					vkFreeMemory(device, allocationHandle, null);
				});
				return new Buffer(handle, allocation, bytes, address);
			} catch (RuntimeException e) {
				vkDestroyBuffer(device, handle, null);
				if (allocation != 0) vkFreeMemory(device, allocation, null);
				throw e;
			}
		}
	}

	ByteBuffer map(Buffer buffer, MemoryStack stack) {
		var pointer = stack.mallocPointer(1);
		check(vkMapMemory(device, buffer.memory, 0, buffer.size, 0, pointer), "map memory");
		return MemoryUtil.memByteBuffer(pointer.get(0), (int) buffer.size).order(ByteOrder.nativeOrder());
	}

	void barrier(VkCommandBuffer command, int fromStage, int toStage, int from, int to) {
		try (var stack = MemoryStack.stackPush()) {
			var memory = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(from).dstAccessMask(to);
			vkCmdPipelineBarrier(command, fromStage, toStage, 0, memory, null, null);
		}
	}

	VkAccelerationStructureBuildGeometryInfoKHR.Buffer buildInfo(int type, int flags,
			VkAccelerationStructureGeometryKHR.Buffer geometries, MemoryStack stack) {
		return VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack).sType$Default()
			.type(type).flags(flags).mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
			.geometryCount(geometries.remaining()).pGeometries(geometries);
	}

	BuildTarget allocateAcceleration(VkAccelerationStructureBuildGeometryInfoKHR info, int count,
									 int scratchAlignment, VulkanRaySceneResources scratchOwner, MemoryStack stack) {
		var sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
		vkGetAccelerationStructureBuildSizesKHR(device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
			info, stack.ints(count), sizes);
		var storage = buffer(sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
			false);
		var scratch = scratchOwner.buffer(Math.max(1, sizes.buildScratchSize()) + scratchAlignment - 1L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
			false);
		var create = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
			.buffer(storage.handle).size(sizes.accelerationStructureSize()).type(info.type());
		var value = stack.mallocLong(1);
		check(vkCreateAccelerationStructureKHR(device, create, null, value), "create acceleration structure");
		long handle = value.get(0);
		cleanup.push(() -> vkDestroyAccelerationStructureKHR(device, handle, null));
		long address = vkGetAccelerationStructureDeviceAddressKHR(device,
			VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(handle));
		if (address == 0) throw new IllegalStateException("zero acceleration structure address");
		long scratchAddress = (scratch.address + scratchAlignment - 1L) & -((long) scratchAlignment);
		return new BuildTarget(new Acceleration(handle, address), scratchAddress);
	}

	void recordBuild(VkCommandBuffer command, VkAccelerationStructureBuildGeometryInfoKHR.Buffer build,
							 BuildTarget target, int count, long indirectRange, MemoryStack stack) {
		build.dstAccelerationStructure(target.acceleration.handle).scratchData().deviceAddress(target.scratchAddress);
		if (indirectRange != 0) {
			var maxPrimitiveCounts = stack.pointers(MemoryUtil.memAddress(stack.ints(count)));
			vkCmdBuildAccelerationStructuresIndirectKHR(command, build, stack.longs(indirectRange),
				stack.ints(VkAccelerationStructureBuildRangeInfoKHR.SIZEOF), maxPrimitiveCounts);
		} else {
			var range = VkAccelerationStructureBuildRangeInfoKHR.calloc(stack).primitiveCount(count);
			vkCmdBuildAccelerationStructuresKHR(command, build, stack.pointers(range.address()));
		}
	}

	static int scratchAlignment(VkPhysicalDevice physical, MemoryStack stack) {
		var properties = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
		vkGetPhysicalDeviceProperties2(physical,
			VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(properties.address()));
		int value = properties.minAccelerationStructureScratchOffsetAlignment();
		if (value <= 0 || Integer.bitCount(value) != 1) throw new IllegalStateException("bad scratch alignment");
		return value;
	}

	VkAccelerationStructureBuildGeometryInfoKHR.Buffer topLevel(Buffer instances, MemoryStack stack) {
		var geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
		geometry.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR).geometry().instances()
			.sType$Default().arrayOfPointers(false).data().deviceAddress(instances.address);
		return buildInfo(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
			VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR, geometry, stack);
	}

	@Override
	public void close() {
		while (!cleanup.isEmpty()) cleanup.pop().run();
	}
}
