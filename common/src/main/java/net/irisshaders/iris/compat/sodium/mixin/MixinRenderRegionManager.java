package net.irisshaders.iris.compat.sodium.mixin;

import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.irisshaders.iris.mixinterface.ShadowRenderRegion;
import net.irisshaders.iris.vulkan.VulkanPackResources;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

@Mixin(RenderRegionManager.class)
public class MixinRenderRegionManager {
	@Inject(method = "uploadResults(Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V",
		at = @At("RETURN"), remap = false)
	private void iris$invalidateUploadedRaySections(Collection<BuilderTaskOutput> outputs, UniformBufferManager uniforms, CallbackInfo ci) {
		var resources = VulkanPackResources.active();
		if (resources == null) return;
		for (var output : outputs) {
			if (output instanceof ChunkBuildOutput mesh) {
				var section = mesh.section;
				resources.invalidateTerrainSection(SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ()));
			}
		}
	}

	@Redirect(method = "uploadResults(Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V", at = @At(value = "INVOKE", target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;clearCachedBatchFor(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;)V"), remap = false, require = 3)
	private void iris$clearBatchesAfterUpload(RenderRegion region, TerrainRenderPass pass) {
		((ShadowRenderRegion) region).iris$forceClearBatchFor(pass);
	}
}
