package dev.graft.legacy;

import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.util.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

/**
 * World.func_175626_b, the light of the sky and of blocks at a position, asked for every (block) entity drawn in every
 * frame. The game looks up the block twice, and for one that takes its light from its neighbours (chests, signs, heads)
 * five positions twice, each with its own chunk lookup. The same questions here, each asked once. The bridge agent
 * calls this from World (graft.bridge.lightLookup).
 */
public final class LightLookup {
	private static final int LIMIT = 30000000, SKY = 15; // what the game answers for the sky outside the loaded world

	private static boolean outside(int x, int y, int z) {
		return x < -LIMIT || z < -LIMIT || x >= LIMIT || z >= LIMIT || y < 0 || y >= 256;
	}

	/** The sky's light << 20, the blocks' (at least min) << 4; -1 = another kind of world, the game has to look. */
	public static int combined(World world, BlockPos pos, int min) {
		if (world.getClass() != WorldClient.class) {
			return -1;
		}
		boolean dark = world.field_73011_w.func_177495_o();
		int x = pos.func_177958_n(), y = pos.func_177956_o(), z = pos.func_177952_p();
		if (y < 0) {
			y = 0;
			pos = new BlockPos(x, 0, z);
		}
		int sky, block;
		if (outside(x, y, z) || !world.func_175667_e(pos)) {
			sky = SKY;
			block = 0;
		} else {
			Chunk chunk = world.func_175726_f(pos);
			if (world.func_180495_p(pos).func_177230_c().func_149710_n()) {
				sky = block = 0;
				for (int i = 0; i < 5; i++) {
					int nx = i == 1 ? x + 1 : i == 2 ? x - 1 : x, ny = i == 0 ? y + 1 : y, nz = i == 3 ? z + 1 : i == 4 ? z - 1 : z;
					if (outside(nx, ny, nz)) {
						sky = SKY;
						continue;
					}
					BlockPos next = new BlockPos(nx, ny, nz);
					Chunk c = chunk;
					if (nx >> 4 != x >> 4 || nz >> 4 != z >> 4) {
						if (!world.func_175667_e(next)) {
							sky = SKY;
							continue;
						}
						c = world.func_175726_f(next);
					}
					if (!dark) {
						sky = Math.max(sky, c.func_177413_a(EnumSkyBlock.SKY, next));
					}
					block = Math.max(block, c.func_177413_a(EnumSkyBlock.BLOCK, next));
				}
			} else {
				sky = dark ? 0 : chunk.func_177413_a(EnumSkyBlock.SKY, pos);
				block = chunk.func_177413_a(EnumSkyBlock.BLOCK, pos);
			}
		}
		return (dark ? 0 : sky) << 20 | Math.max(block, min) << 4;
	}

	private LightLookup() {
	}
}
