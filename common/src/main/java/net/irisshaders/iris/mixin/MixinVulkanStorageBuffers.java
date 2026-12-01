package net.irisshaders.iris.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import org.lwjgl.vulkan.VK10;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(VulkanConst.class)
public class MixinVulkanStorageBuffers {
	@Inject(method = "bufferUsageToVk", at = @At("RETURN"), cancellable = true)
	private static void iris$storageUsage(int usage, CallbackInfoReturnable<Integer> cir) {
		if ((usage & ShaderStorageBuffer.USAGE_STORAGE) != 0) {
			cir.setReturnValue(cir.getReturnValueI() | VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		}
	}
}
