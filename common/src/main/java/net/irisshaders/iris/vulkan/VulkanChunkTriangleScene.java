package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.caffeinemc.mods.sodium.client.gpu.GPULimits;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataUnsafe;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.irisshaders.iris.compat.sodium.SodiumTerrainAccess;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.irisshaders.iris.vertices.sodium.terrain.XHFPModelVertexType;
import net.minecraft.core.SectionPos;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR;
import org.lwjgl.vulkan.VkAccelerationStructureInstanceKHR;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRRayTracingPositionFetch.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR;
import static org.lwjgl.vulkan.VK12.*;

final class VulkanChunkTriangleScene implements AutoCloseable {
	static final int TABLE_BINDING = 8;
	private static final int MATERIAL_BYTES = 4 * Integer.BYTES;
	private static final int HORIZONTAL_SECTION_RADIUS = 6;
	private static final int VERTICAL_SECTION_RADIUS = 4;
	private static final int HORIZONTAL_SECTION_COUNT = 2 * HORIZONTAL_SECTION_RADIUS + 1;
	static final int TABLE_BYTES = Long.BYTES * (1 + HORIZONTAL_SECTION_COUNT * HORIZONTAL_SECTION_COUNT * (2 * VERTICAL_SECTION_RADIUS + 1));
	private static final int POSITION_BYTES = 3 * Float.BYTES;
	private static final int BATCH_VERTEX_LIMIT = 1 << 20;
	private static final int STRUCTURE_STAGE = VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
	private static final int STRUCTURE_READ = VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR;
	private static final int STRUCTURE_WRITE = VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR;
	private static final int BUILD_INPUT = VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;

	private record Section(int x, int y, int z, VulkanRaySceneResources allocation,
						   VulkanRaySceneResources.Acceleration blas, VulkanRaySceneResources.Buffer material) { }
	private record Selection(SectionStorage source, int x, int y, int z) { }
	private record Span(GpuBufferSlice vertices, int vertexCount, boolean translucent) { }
	private record Job(long key, RenderSection section, List<Span> spans, int vertexCount) { }
	private record Pending(Job job, VulkanRaySceneResources allocation, VulkanRaySceneResources.Buffer materials) { }

	private final VkDevice device;
	private final int scratchAlignment;
	private final VulkanChunkGeometryDecoder decoder;
	private Long2ObjectLinkedOpenHashMap<Section> activeSections = new Long2ObjectLinkedOpenHashMap<>();
	private final LongOpenHashSet invalidated = new LongOpenHashSet();
	private Selection selection;
	private boolean residentChanged;
	private VulkanRaySceneResources indexAllocation;
	private VulkanRaySceneResources.Buffer indexBuffer;
	private int indexQuads;
	private VulkanRaySceneResources topAllocation;
	private VulkanRaySceneResources.Acceleration tlas;

	VulkanChunkTriangleScene(VkDevice device) {
		this.device = device;
		try (var stack = MemoryStack.stackPush()) {
			this.scratchAlignment = VulkanRaySceneResources.scratchAlignment(device.getPhysicalDevice(), stack);
		}
		this.decoder = new VulkanChunkGeometryDecoder(device);
	}

	void invalidate(long key) {
		this.residentChanged = true;
		if (this.activeSections.containsKey(key)) this.invalidated.add(key);
	}

	long prepare(VkCommandBuffer command, VulkanGpuBuffer table) {
		var source = SodiumTerrainAccess.current();
		var camera = CameraUniforms.getCameraPositionInt(CameraUniforms.getUnshiftedCameraPosition());
		var view = new Selection(source, camera.x >> 4, camera.y >> 4, camera.z >> 4);
		if (!this.residentChanged && view.equals(this.selection)) return this.tlas.handle();

		boolean reuse = this.selection != null && source == this.selection.source;
		var selected = new Long2ObjectLinkedOpenHashMap<Section>();
		var jobs = new ArrayList<Job>();
		var format = (XHFPModelVertexType) WorldRenderingSettings.INSTANCE.getVertexFormat();
		if (source != null) {
			int stride = format.getVertexFormat().getVertexSize();
			for (int z = view.z - HORIZONTAL_SECTION_RADIUS; z <= view.z + HORIZONTAL_SECTION_RADIUS; z++) {
				for (int y = view.y - VERTICAL_SECTION_RADIUS; y <= view.y + VERTICAL_SECTION_RADIUS; y++) {
					for (int x = view.x - HORIZONTAL_SECTION_RADIUS; x <= view.x + HORIZONTAL_SECTION_RADIUS; x++) {
						long key = SectionPos.asLong(x, y, z);
						var retained = reuse && !this.invalidated.contains(key) ? this.activeSections.get(key) : null;
						if (retained != null) {
							selected.put(key, retained);
							continue;
						}
						var section = source.getConsistent(key);
						if (section == null) continue;
						var job = readResidentMesh(key, section, stride);
						if (job.vertexCount != 0) jobs.add(job);
					}
				}
			}
		}
		int originX = camera.x & ~1023, originY = camera.y & ~1023, originZ = camera.z & ~1023;
		boolean rebase = this.selection != null && ((this.selection.x >> 6) != (view.x >> 6)
			|| (this.selection.y >> 6) != (view.y >> 6) || (this.selection.z >> 6) != (view.z >> 6));
		if (jobs.isEmpty() && selected.equals(this.activeSections) && !rebase && this.tlas != null) {
			this.updateSelection(view);
			return this.tlas.handle();
		}

		var temporary = new VulkanRaySceneResources(this.device);
		var nextTop = new VulkanRaySceneResources(this.device);
		try (var stack = MemoryStack.stackPush()) {
			if (!jobs.isEmpty()) {
				int maxQuads = jobs.stream().mapToInt(job -> job.vertexCount / 4).max().orElseThrow();
				this.ensureIndices(maxQuads, stack);
				temporary.barrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
				this.buildPending(command, jobs, selected, temporary, format);
			}

			var nextTlas = this.buildTop(command, selected, temporary, nextTop, originX, originY, originZ, stack);
			this.publishMaterialAddresses(command, selected, table, temporary, stack);
			for (var entry : this.activeSections.long2ObjectEntrySet()) {
				if (selected.get(entry.getLongKey()) != entry.getValue()) retire(entry.getValue().allocation);
			}
			retire(this.topAllocation);
			this.activeSections = selected;
			this.updateSelection(view);
			this.topAllocation = nextTop;
			this.tlas = nextTlas;
			return this.tlas.handle();
		} catch (RuntimeException | Error failure) {
			retire(nextTop);
			for (var next : selected.long2ObjectEntrySet()) {
				if (this.activeSections.get(next.getLongKey()) != next.getValue()) retire(next.getValue().allocation);
			}
			throw failure;
		} finally {
			retire(temporary);
		}
	}

	private static Job readResidentMesh(long key, RenderSection section, int stride) {
		var region = section.getRegion();
		var spans = new ArrayList<Span>(DefaultTerrainRenderPasses.ALL.length);
		int vertexCount = 0;
		for (var pass : DefaultTerrainRenderPasses.ALL) {
			var storage = region.getStorage(pass);
			if (storage == null) continue;
			long pointer = storage.getDataPointer(section.getSectionIndex());
			int count = 0;
			for (int facing = 0; facing < ModelQuadFacing.COUNT; facing++) {
				count = Math.addExact(count, Math.toIntExact(SectionRenderDataUnsafe.getVertexCount(pointer, facing)));
			}
			if (count == 0) continue;
			long offset = SectionRenderDataUnsafe.getBaseVertex(pointer) * stride;
			var vertices = region.getResources().getGeometryBuffer().slice(offset, (long) count * stride);
			spans.add(new Span(vertices, count, pass.isTranslucent()));
			vertexCount = Math.addExact(vertexCount, count);
		}
		return new Job(key, section, spans, vertexCount);
	}

	private void updateSelection(Selection view) {
		this.selection = view;
		this.invalidated.clear();
		this.residentChanged = false;
	}

	private void ensureIndices(int quads, MemoryStack stack) {
		if (quads <= this.indexQuads) return;
		int capacity = Math.max(quads, this.indexQuads * 2);
		var allocation = new VulkanRaySceneResources(this.device);
		try {
			var indices = allocation.buffer((long) capacity * 6 * Integer.BYTES, BUILD_INPUT, true);
			var data = allocation.map(indices, stack).asIntBuffer();
			for (int q = 0; q < capacity; q++) {
				int v = q * 4;
				data.put(v).put(v + 1).put(v + 2).put(v + 2).put(v + 3).put(v);
			}
			vkUnmapMemory(this.device, indices.memory());
			retire(this.indexAllocation);
			this.indexAllocation = allocation;
			this.indexBuffer = indices;
			this.indexQuads = capacity;
		} catch (RuntimeException | Error failure) {
			allocation.close();
			throw failure;
		}
	}

	private void buildPending(VkCommandBuffer command, List<Job> jobs, Long2ObjectLinkedOpenHashMap<Section> selected,
							  VulkanRaySceneResources temporary, XHFPModelVertexType format) {
		for (int first = 0; first < jobs.size();) {
			int last = first;
			int vertexCount = 0;
			while (last < jobs.size()) {
				int count = jobs.get(last).vertexCount;
				if (last > first && vertexCount + count > BATCH_VERTEX_LIMIT) break;
				vertexCount += count;
				last++;
			}
			this.buildBatch(command, jobs.subList(first, last), selected, temporary, vertexCount, format);
			first = last;
		}
	}

	private void buildBatch(VkCommandBuffer command, List<Job> jobs, Long2ObjectLinkedOpenHashMap<Section> selected,
							VulkanRaySceneResources temporary, int vertexCount, XHFPModelVertexType format) {
		try (var stack = MemoryStack.stackPush()) {
			var vertices = temporary.buffer((long) vertexCount * POSITION_BYTES,
				BUILD_INPUT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
			int wordsPerVertex = format.getVertexFormat().getVertexSize() / Integer.BYTES;
			int blockIdWord = format.getBlockIdOffset() / Integer.BYTES;
			int midBlockWord = format.getMidBlockOffset() / Integer.BYTES;
			var pending = new ArrayList<Pending>(jobs.size());
			try {
				int destinationVertex = 0;
				for (var job : jobs) {
					var allocation = new VulkanRaySceneResources(this.device);
					VulkanRaySceneResources.Buffer materials;
					try {
						materials = allocation.buffer((long) job.vertexCount * MATERIAL_BYTES,
							VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
					} catch (RuntimeException | Error failure) {
						allocation.close();
						throw failure;
					}
					pending.add(new Pending(job, allocation, materials));
					int materialVertex = 0;
					for (var span : job.spans) {
						try (var dispatchStack = MemoryStack.stackPush()) {
							int sourceWord = this.decoder.bind(command, span.vertices, vertices, materials, dispatchStack);
							this.decoder.decode(command, sourceWord, destinationVertex, span.vertexCount, wordsPerVertex,
								materialVertex, blockIdWord, midBlockWord, span.translucent, dispatchStack);
						}
						destinationVertex += span.vertexCount;
						materialVertex += span.vertexCount;
					}
				}
				temporary.barrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_HOST_BIT,
					STRUCTURE_STAGE | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
					VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_HOST_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

				int v = 0;
				for (var entry : pending) {
					this.buildSection(command, entry, selected, temporary, vertices.address() + (long) v * POSITION_BYTES);
					v += entry.job.vertexCount;
				}
			} catch (RuntimeException | Error failure) {
				for (var entry : pending) {
					if (!selected.containsKey(entry.job.key)) retire(entry.allocation);
				}
				throw failure;
			}
		}
	}

	private void buildSection(VkCommandBuffer command, Pending entry, Long2ObjectLinkedOpenHashMap<Section> selected,
							  VulkanRaySceneResources temporary, long vertexAddress) {
		var job = entry.job;
		var allocation = entry.allocation;
		try (var stack = MemoryStack.stackPush()) {
			var geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
			var triangles = geometry.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
				.geometry().triangles().sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
				.vertexStride(POSITION_BYTES).maxVertex(job.vertexCount - 1).indexType(VK_INDEX_TYPE_UINT32);
			triangles.vertexData().deviceAddress(vertexAddress);
			triangles.indexData().deviceAddress(this.indexBuffer.address());
			int triangleCount = job.vertexCount / 2;
			var build = allocation.buildInfo(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
				VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
					| VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR, geometry, stack);
			var target = allocation.allocateAcceleration(build.get(0), triangleCount, this.scratchAlignment, temporary, stack);
			allocation.recordBuild(command, build, target, triangleCount, 0, stack);
			var section = job.section;
			selected.put(job.key, new Section(section.getOriginX(), section.getOriginY(),
				section.getOriginZ(), allocation, target.acceleration(), entry.materials));
		}
	}

	private void publishMaterialAddresses(VkCommandBuffer command, Long2ObjectLinkedOpenHashMap<Section> selected,
										  VulkanGpuBuffer table, VulkanRaySceneResources barriers, MemoryStack stack) {
		int bytes = (selected.size() + 1) * Long.BYTES;
		var addresses = stack.malloc(bytes).order(java.nio.ByteOrder.nativeOrder());
		addresses.putFloat(1.0f / (1 << GPULimits.getSubTexelPrecisionBits())).putInt(selected.size());
		for (var section : selected.values()) addresses.putLong(section.material.address());
		addresses.flip();
		barriers.barrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
			VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
		vkCmdUpdateBuffer(command, table.vkBuffer(), 0, addresses);
		barriers.barrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
			VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
	}

	private VulkanRaySceneResources.Acceleration buildTop(VkCommandBuffer command, Long2ObjectLinkedOpenHashMap<Section> selected,
													VulkanRaySceneResources temporary, VulkanRaySceneResources allocation,
													int originX, int originY, int originZ, MemoryStack stack) {
		int count = selected.size();
		var instances = temporary.buffer((long) Math.max(1, count) * VkAccelerationStructureInstanceKHR.SIZEOF,
			BUILD_INPUT, true);
		long mapped = MemoryUtil.memAddress(temporary.map(instances, stack));
		try {
			var matrix = stack.floats(1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0);
			int i = 0;
			for (var section : selected.values()) {
				var instance = VkAccelerationStructureInstanceKHR.create(mapped + (long) i * VkAccelerationStructureInstanceKHR.SIZEOF);
				matrix.put(3, section.x - originX).put(7, section.y - originY).put(11, section.z - originZ);
				instance.transform().matrix(matrix);
				instance.instanceCustomIndex(i).mask(1).instanceShaderBindingTableRecordOffset(0)
					.flags(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR)
					.accelerationStructureReference(section.blas.address());
				i++;
			}
		} finally {
			vkUnmapMemory(this.device, instances.memory());
		}
		temporary.barrier(command, STRUCTURE_STAGE | VK_PIPELINE_STAGE_HOST_BIT, STRUCTURE_STAGE,
			STRUCTURE_WRITE | VK_ACCESS_HOST_WRITE_BIT, STRUCTURE_READ | VK_ACCESS_SHADER_READ_BIT);
		var geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
		geometry.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR).geometry().instances()
			.sType$Default().arrayOfPointers(false).data().deviceAddress(instances.address());
		var build = allocation.buildInfo(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
			VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR, geometry, stack);
		var target = allocation.allocateAcceleration(build.get(0), count, this.scratchAlignment, temporary, stack);
		allocation.recordBuild(command, build, target, count, 0, stack);
		temporary.barrier(command, STRUCTURE_STAGE, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
			STRUCTURE_WRITE, STRUCTURE_READ);
		return target.acceleration();
	}

	private static void retire(VulkanRaySceneResources allocation) {
		if (allocation != null) VulkanCommandBridge.deleteWhenDone(allocation::close);
	}

	@Override
	public void close() {
		if (this.topAllocation != null) this.topAllocation.close();
		if (this.indexAllocation != null) this.indexAllocation.close();
		for (var section : this.activeSections.values()) section.allocation.close();
		this.decoder.close();
	}
}
