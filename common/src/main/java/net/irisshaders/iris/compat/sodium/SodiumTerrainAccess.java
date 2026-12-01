package net.irisshaders.iris.compat.sodium;

import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;

public interface SodiumTerrainAccess {
	SectionStorage iris$getTerrainSections();

	static SectionStorage current() {
		return ((SodiumTerrainAccess) SodiumWorldRenderer.instance()).iris$getTerrainSections();
	}
}
