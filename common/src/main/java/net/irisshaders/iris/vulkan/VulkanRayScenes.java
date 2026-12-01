package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.features.FeatureFlags;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;

final class VulkanRayScenes implements AutoCloseable {
	enum Scene {
		TERRAIN(FeatureFlags.RAY_QUERY_CHUNKS, VulkanChunkTriangleScene.TABLE_BINDING),
		ENTITIES(FeatureFlags.RAY_QUERY_ENTITIES, VulkanEntityTriangleScene.INPUT_BINDING);

		final FeatureFlags feature;
		final int inputBinding;

		Scene(FeatureFlags feature, int inputBinding) {
			this.feature = feature;
			this.inputBinding = inputBinding;
		}

		static Scene fromUniform(String name) {
			return name.equals(ShaderResourceLayout.ENTITY_SCENE) ? ENTITIES : TERRAIN;
		}
	}

	private final PackSamplers pack;
	private final EnumMap<Scene, ShaderStorageBuffer> inputs = new EnumMap<>(Scene.class);
	private final EnumSet<Scene> worldScenes = EnumSet.noneOf(Scene.class);
	private final long[] handles = new long[Scene.values().length];
	private VulkanChunkTriangleScene terrain;
	private VulkanEntityTriangleScene entities;

	VulkanRayScenes(PackSamplers pack) {
		this.pack = pack;
	}

	void register(Scene scene, boolean worldShader) {
		this.inputs.computeIfAbsent(scene, this::validateInput);
		if (worldShader) this.worldScenes.add(scene);
	}

	private ShaderStorageBuffer validateInput(Scene scene) {
		if (!this.pack.enablesFeature(scene.feature)) {
			throw new IllegalArgumentException("ray query scene requires shader pack feature " + scene.feature);
		}
		var buffer = this.pack.getStorageBuffer(scene.inputBinding);
		if (buffer.isRelative()) {
			throw new IllegalArgumentException("bufferObject." + scene.inputBinding + " must have a fixed size for ray query");
		}
		long bytes = buffer.getSize();
		if (scene == Scene.TERRAIN ? bytes < VulkanChunkTriangleScene.TABLE_BYTES : bytes != VulkanEntityTriangleScene.INPUT_BYTES) {
			throw new IllegalArgumentException("invalid size of bufferObject." + scene.inputBinding + " for " + scene.feature);
		}
		return buffer;
	}

	void beginFrame() {
		Arrays.fill(this.handles, 0);
	}

	void invalidateTerrainSection(long key) {
		if (this.terrain != null) this.terrain.invalidate(key);
	}

	void prepareWorld() {
		if (this.worldScenes.isEmpty()) return;
		((VulkanRenderBackend) Iris.getRenderBackend()).textures.flush();
		try (var stack = MemoryStack.stackPush()) {
			this.prepare(this.worldScenes, VulkanCommandBridge.commandBuffer(), stack);
		}
	}

	void prepare(Iterable<Scene> scenes, VkCommandBuffer command, MemoryStack stack) {
		for (var scene : scenes) {
			int slot = scene.ordinal();
			if (this.handles[slot] != 0) continue;
			var input = (VulkanGpuBuffer) this.inputs.get(scene).buffer();
			var device = VulkanCommandBridge.getDevice().vkDevice();
			this.handles[slot] = switch (scene) {
				case TERRAIN -> {
					if (this.terrain == null) this.terrain = new VulkanChunkTriangleScene(device);
					yield this.terrain.prepare(command, input);
				}
				case ENTITIES -> {
					if (this.entities == null) this.entities = new VulkanEntityTriangleScene(device, stack);
					yield this.entities.record(command, input, stack);
				}
			};
		}
	}

	long prepared(Scene scene) {
		long handle = this.handles[scene.ordinal()];
		if (handle == 0) throw new IllegalStateException("ray query scene was not prepared for this frame: " + scene.feature);
		return handle;
	}

	@Override
	public void close() {
		if (this.terrain != null) VulkanCommandBridge.deleteWhenDone(this.terrain::close);
		if (this.entities != null) VulkanCommandBridge.deleteWhenDone(this.entities::close);
	}
}
