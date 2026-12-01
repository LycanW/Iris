package net.irisshaders.iris.compat.sodium.mixin;

import net.caffeinemc.mods.sodium.client.gui.SodiumOptions;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import net.irisshaders.iris.compat.sodium.SodiumTerrainAccess;
import net.irisshaders.iris.vulkan.VulkanPackResources;
import net.minecraft.core.SectionPos;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderSectionManager.class)
public class MixinRenderSectionManager implements SodiumTerrainAccess {
	@Shadow(remap = false)
	@Final
	private SectionStorage renderSections;

	@Override
	public SectionStorage iris$getTerrainSections() {
		return this.renderSections;
	}

	@Inject(method = "onSectionRemoved", at = @At("RETURN"), remap = false)
	private void iris$discardRaySection(int x, int y, int z, CallbackInfo ci) {
		var resources = VulkanPackResources.active();
		if (resources != null) resources.invalidateTerrainSection(SectionPos.asLong(x, y, z));
	}

	@ModifyArg(method = "<init>", remap = false, at = @At(value = "INVOKE", target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/DefaultChunkRenderer;<init>(Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/ChunkVertexType;)V"))
	private ChunkVertexType iris$useExtendedVertexFormat$1(ChunkVertexType vertexType) {
		return WorldRenderingSettings.INSTANCE.getVertexFormat();
	}

	@ModifyArg(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/executor/ChunkBuilder;<init>(Lnet/minecraft/client/multiplayer/ClientLevel;Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/ChunkVertexType;)V"))
	private ChunkVertexType iris$useExtendedVertexFormat$2(ChunkVertexType vertexType) {
		return WorldRenderingSettings.INSTANCE.getVertexFormat();
	}

	@Redirect(method = "getSearchDistance", remap = false, at = @At(value = "FIELD", target = "Lnet/caffeinemc/mods/sodium/client/gui/SodiumOptions$PerformanceSettings;useFogOcclusion:Z", remap = false))
	private boolean iris$disableFogOcclusion(SodiumOptions.PerformanceSettings instance) {
		if (Iris.getCurrentPack().isPresent()) {
			return false;
		} else {
			return instance.useFogOcclusion;
		}
	}
}
