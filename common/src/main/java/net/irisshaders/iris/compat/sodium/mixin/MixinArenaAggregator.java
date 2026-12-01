package net.irisshaders.iris.compat.sodium.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.caffeinemc.mods.sodium.client.gpu.arena.ArenaAggregator;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(ArenaAggregator.class)
public class MixinArenaAggregator {
	@ModifyArg(method = "getBufferOfSizeAtLeast", at = @At(value = "INVOKE",
		target = "Lcom/mojang/renderpearl/api/device/GpuDevice;createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/renderpearl/api/buffers/GpuBuffer;"),
		index = 1, remap = false)
	private int iris$rayTerrainUsage(int usage) {
		if ((usage & GpuBuffer.USAGE_VERTEX) != 0 && WorldRenderingSettings.INSTANCE.hasRayQueryTerrain()) {
			return usage | ShaderStorageBuffer.USAGE_STORAGE;
		}
		return usage;
	}
}
