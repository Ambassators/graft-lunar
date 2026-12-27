package dev.graft.legacy;

import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.util.BlockPos;

/** The 1.8.9 branches of Vape 4.21 PlayerSimulationUtil used by legacy Freecam. */
final class PlayerSimulationUtil {
    private PlayerSimulationUtil() {}

    static EntityOtherPlayerMP copy(WorldClient world, EntityPlayerSP player) {
        EntityOtherPlayerMP p = new EntityOtherPlayerMP(world, player.func_146103_bH());
        p.func_180432_n(player);
        p.func_70107_b(player.field_70165_t, player.field_70163_u, player.field_70161_v);
        p.field_70169_q = player.field_70169_q;
        p.field_70167_r = player.field_70167_r;
        p.field_70166_s = player.field_70166_s;
        p.field_70142_S = player.field_70142_S;
        p.field_70137_T = player.field_70137_T;
        p.field_70136_U = player.field_70136_U;
        p.func_174826_a(player.func_174813_aQ());
        p.field_70159_w = player.field_70159_w;
        p.field_70181_x = player.field_70181_x;
        p.field_70179_y = player.field_70179_y;
        p.field_70177_z = player.field_70177_z;
        p.field_70126_B = player.field_70126_B;
        p.field_70125_A = player.field_70125_A;
        p.field_70127_C = player.field_70127_C;
        p.field_70701_bs = player.field_70701_bs;
        p.field_70702_br = player.field_70702_br;
        p.func_70031_b(player.func_70051_ag());
        p.func_70659_e(player.func_70689_ay());
        p.field_70747_aH = player.field_70747_aH;
        p.field_70173_aa = player.field_70173_aa;
        p.field_70138_W = player.field_70138_W;
        return p;
    }

    static void tick(WorldClient world, EntityOtherPlayerMP p) {
        if (Math.abs(p.field_70159_w) < 0.005) p.field_70159_w = 0;
        if (Math.abs(p.field_70181_x) < 0.005) p.field_70181_x = 0;
        if (Math.abs(p.field_70179_y) < 0.005) p.field_70179_y = 0;
        p.field_70702_br *= 0.98f;
        p.field_70701_bs *= 0.98f;
        double offset = p.field_70130_N * 0.35;
        double y = p.func_174813_aQ().field_72338_b + 0.5;
        pushOut(world, p, p.field_70165_t - offset, y, p.field_70161_v + offset);
        pushOut(world, p, p.field_70165_t - offset, y, p.field_70161_v - offset);
        pushOut(world, p, p.field_70165_t + offset, y, p.field_70161_v - offset);
        pushOut(world, p, p.field_70165_t + offset, y, p.field_70161_v + offset);
        travel(world, p, p.field_70702_br, p.field_70701_bs);
    }

    private static boolean clear(WorldClient world, int x, int y, int z) {
        return !world.func_180495_p(new BlockPos(x, y, z)).func_177230_c().func_149721_r()
                && !world.func_180495_p(new BlockPos(x, y + 1, z)).func_177230_c().func_149721_r();
    }

    private static void pushOut(WorldClient world, EntityOtherPlayerMP p, double x, double y, double z) {
        int bx = (int)Math.floor(x), by = (int)Math.floor(y), bz = (int)Math.floor(z);
        if (clear(world, bx, by, bz)) return;
        double dx = x - bx, dz = z - bz;
        double nearest = 9999.0;
        int side = -1;
        if (clear(world, bx - 1, by, bz) && dx < nearest) {
            nearest = dx;
            side = 0;
        }
        if (clear(world, bx + 1, by, bz) && 1 - dx < nearest) {
            nearest = 1 - dx;
            side = 1;
        }
        if (clear(world, bx, by, bz - 1) && dz < nearest) {
            nearest = dz;
            side = 4;
        }
        if (clear(world, bx, by, bz + 1) && 1 - dz < nearest) side = 5;
        if (side == 0) p.field_70159_w = -0.1f;
        if (side == 1) p.field_70159_w = 0.1f;
        if (side == 4) p.field_70179_y = -0.1f;
        if (side == 5) p.field_70179_y = 0.1f;
    }

    private static float friction(WorldClient world, EntityOtherPlayerMP p) {
        if (!p.field_70122_E) return 0.91f;
        BlockPos below = new BlockPos((int)Math.floor(p.field_70165_t),
                (int)Math.floor(p.func_174813_aQ().field_72338_b) - 1, (int)Math.floor(p.field_70161_v));
        return world.func_180495_p(below).func_177230_c().field_149765_K * 0.91f;
    }

    private static void travel(WorldClient world, EntityOtherPlayerMP p, float strafe, float forward) {
        p.field_70145_X = false;
        if (p.func_70090_H() && !p.field_71075_bZ.field_75100_b) {
            float drag = 0.8f, speed = 0.02f;
            float depth = Math.min(3, EnchantmentHelper.func_180318_b(p));
            if (!p.field_70122_E) depth *= 0.5f;
            if (depth > 0) {
                drag += (0.54600006f - drag) * depth / 3.0f;
                speed += (p.func_70689_ay() - speed) * depth / 3.0f;
            }
            swim(p, strafe, forward, speed, drag, 0.8f);
            return;
        }
        if (p.func_180799_ab() && !p.field_71075_bZ.field_75100_b) {
            swim(p, strafe, forward, 0.02f, 0.5f, 0.5f);
            return;
        }
        float drag = friction(world, p);
        float factor = 0.16277136f / (drag * drag * drag);
        p.func_70060_a(strafe, forward, p.field_70122_E ? p.func_70689_ay() * factor : p.field_70747_aH);
        drag = friction(world, p);
        if (p.func_70617_f_()) {
            p.field_70159_w = Math.max(-0.15f, Math.min(0.15f, p.field_70159_w));
            p.field_70179_y = Math.max(-0.15f, Math.min(0.15f, p.field_70179_y));
            p.field_70143_R = 0;
            if (p.field_70181_x < -0.15) p.field_70181_x = -0.15;
            if (p.func_70093_af() && p.field_70181_x < 0) p.field_70181_x = 0;
        }
        p.func_70091_d(p.field_70159_w, p.field_70181_x, p.field_70179_y);
        if (p.field_70123_F && p.func_70617_f_()) p.field_70181_x = 0.2;
        BlockPos pos = new BlockPos((int)p.field_70165_t, 0, (int)p.field_70161_v);
        if (world.field_72995_K && (!world.func_175667_e(pos) || !world.func_175726_f(pos).func_177410_o())) {
            p.field_70181_x = p.field_70163_u > 0 ? -0.1 : 0;
        } else {
            p.field_70181_x -= 0.08;
        }
        p.field_70181_x *= 0.98f;
        p.field_70159_w *= drag;
        p.field_70179_y *= drag;
    }

    private static void swim(EntityOtherPlayerMP p, float strafe, float forward, float speed, float drag, float verticalDrag) {
        double y = p.field_70163_u;
        p.func_70060_a(strafe, forward, speed);
        p.func_70091_d(p.field_70159_w, p.field_70181_x, p.field_70179_y);
        p.field_70159_w *= drag;
        p.field_70181_x *= verticalDrag;
        p.field_70179_y *= drag;
        p.field_70181_x -= 0.02;
        if (p.field_70123_F && p.func_70038_c(p.field_70159_w, p.field_70181_x + 0.6f - p.field_70163_u + y, p.field_70179_y)) {
            p.field_70181_x = 0.3f;
        }
    }
}
