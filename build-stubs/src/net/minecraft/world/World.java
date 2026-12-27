package net.minecraft.world;

import net.minecraft.block.state.IBlockState;
import net.minecraft.util.BlockPos;
import net.minecraft.world.chunk.Chunk;

/** Compile-time shape of the game class (runtime names); never packaged. */
public abstract class World {
	public final WorldProvider field_73011_w = null;

	public boolean func_175667_e(BlockPos pos) {
		return false;
	}

	public Chunk func_175726_f(BlockPos pos) {
		return null;
	}

	public IBlockState func_180495_p(BlockPos pos) {
		return null;
	}
	public boolean field_72995_K;
}
