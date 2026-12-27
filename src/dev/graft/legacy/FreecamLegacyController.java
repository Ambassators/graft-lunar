package dev.graft.legacy;

import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.Packet;
import net.minecraft.network.play.client.C03PacketPlayer;
import net.minecraft.network.play.client.C03PacketPlayer.C04PacketPlayerPosition;
import net.minecraft.network.play.client.C03PacketPlayer.C05PacketPlayerLook;
import net.minecraft.network.play.client.C03PacketPlayer.C06PacketPlayerPosLook;
import net.minecraft.network.play.server.S08PacketPlayerPosLook;
import net.minecraft.network.play.server.S08PacketPlayerPosLook.EnumFlags;
import net.minecraft.network.play.server.S12PacketEntityVelocity;
import net.minecraft.network.play.server.S27PacketExplosion;

/**
 * Vape 4.21 FreecamLegacyController, specialized to 1.8.9. The client hooks supply the
 * event arguments directly, and the SRG fields replace calls through Vape's mapping layer.
 */
final class FreecamLegacyController {
    private final Freecam module;

    FreecamLegacyController(Freecam module) {
        this.module = module;
    }

    void onTick() {
        if (module.world == null || module.player == null || module.player.func_110143_aJ() <= 0.0f) {
            module.disableRequested = true;
        }
        if (module.disableRequested) {
            module.completeDisable();
            return;
        }

        if (module.initializationPending) {
            module.spawnLegacyFakePlayer();
            module.initializationPending = false;
        }
        module.updateLegacyFakePlayerMovement();
    }

    Packet onPacketSend(Packet packet) {
        if (module.fakePlayer == null) return packet;
        if (module.shouldCancelPacket(packet)) return null;
        if (!(packet instanceof C03PacketPlayer)) return packet;
        Packet result = buildMovementPacket();
        module.player.field_175168_bP = module.positionUpdateTicks;
        return result;
    }

    private C04PacketPlayerPosition buildPositionPacket() {
        return new C04PacketPlayerPosition(module.fakePlayer.field_70165_t, module.fakePlayer.field_70163_u, module.fakePlayer.field_70161_v, module.fakePlayer.field_70122_E);
    }

    private C06PacketPlayerPosLook buildPositionLookPacket() {
        return new C06PacketPlayerPosLook(module.fakePlayer.field_70165_t, module.fakePlayer.field_70163_u, module.fakePlayer.field_70161_v, module.fakePlayer.field_70177_z, module.fakePlayer.field_70125_A, module.fakePlayer.field_70122_E);
    }

    private C06PacketPlayerPosLook buildLookOnlyPacket() {
        return new C06PacketPlayerPosLook(module.fakePlayer.field_70159_w, -999.0, module.fakePlayer.field_70179_y, module.fakePlayer.field_70177_z, module.fakePlayer.field_70125_A, module.fakePlayer.field_70122_E);
    }

    // NetHandlerPlayClient has already moved these events onto the game thread.
    boolean onPacketReceive(NetHandlerPlayClient handler, Packet packet) {
        if (module.fakePlayer == null) return false;
        EntityOtherPlayerMP fakePlayer = module.fakePlayer;
        if (packet instanceof S08PacketPlayerPosLook) {
            applyGhostPositionLook(handler, (S08PacketPlayerPosLook) packet);
            return true;
        }
        if (packet instanceof S12PacketEntityVelocity) {
            S12PacketEntityVelocity velocity = (S12PacketEntityVelocity) packet;
            if (velocity.func_149412_c() == module.player.func_145782_y()) {
                fakePlayer.func_70016_h(velocity.func_149411_d() / 8000.0,
                        velocity.func_149410_e() / 8000.0, velocity.func_149409_f() / 8000.0);
            }
        } else if (packet instanceof S27PacketExplosion) {
            S27PacketExplosion explosion = (S27PacketExplosion) packet;
            fakePlayer.field_70159_w += explosion.func_149149_c();
            fakePlayer.field_70181_x += explosion.func_149144_d();
            fakePlayer.field_70179_y += explosion.func_149147_e();
        }
        return false;
    }

    private void applyGhostPositionLook(NetHandlerPlayClient handler, S08PacketPlayerPosLook packet) {
        EntityOtherPlayerMP fakePlayer = module.fakePlayer;
        double x = packet.func_148932_c();
        double y = packet.func_148928_d();
        double z = packet.func_148933_e();
        float yaw = packet.func_148931_f();
        float pitch = packet.func_148930_g();
        java.util.Set<EnumFlags> relative = packet.func_179834_f();
        if (relative.contains(EnumFlags.X)) x += fakePlayer.field_70165_t;
        else fakePlayer.field_70159_w = 0;
        if (relative.contains(EnumFlags.Y)) y += fakePlayer.field_70163_u;
        else fakePlayer.field_70181_x = 0;
        if (relative.contains(EnumFlags.Z)) z += fakePlayer.field_70161_v;
        else fakePlayer.field_70179_y = 0;
        if (relative.contains(EnumFlags.X_ROT)) pitch += fakePlayer.field_70125_A;
        if (relative.contains(EnumFlags.Y_ROT)) yaw += fakePlayer.field_70177_z;
        fakePlayer.func_70080_a(x, y, z, yaw, pitch);
        fakePlayer.field_70177_z = yaw;
        // Preserve vanilla's direct acknowledgement path, outside the normal queued movement updates.
        handler.func_147298_b().func_179290_a(new C06PacketPlayerPosLook(fakePlayer.field_70165_t,
                fakePlayer.field_70163_u, fakePlayer.field_70161_v, fakePlayer.field_70177_z,
                fakePlayer.field_70125_A, false));
    }

    void onPreLivingTravel() {
        EntityPlayerSP player = module.player;
        double horizontalSpeed = module.horizontalSpeed / 5.0 * (module.sprintDown() ? 2.0 : 1.0);
        double verticalSpeed = module.verticalSpeed / 5.0 * (module.sprintDown() ? 2.0 : 1.0);
        player.field_70145_X = true;
        float verticalDirection = player.field_71158_b.field_78901_c ? 1.0f : (player.field_71158_b.field_78899_d ? -1.0f : 0.0f);
        double verticalMotion = (double)(verticalDirection * 0.42f) * verticalSpeed;
        player.field_70181_x = verticalMotion;
        player.field_71158_b.field_78899_d = false;
        player.func_70031_b(false);
        double strafe = player.field_71158_b.field_78900_b;
        double forward = player.field_71158_b.field_78902_a;
        float yaw = player.field_70177_z;
        if (strafe == 0.0 && forward == 0.0) {
            player.field_70159_w = 0.0;
            player.field_70179_y = 0.0;
        } else {
            if (strafe != 0.0) {
                if (forward > 0.0) {
                    yaw += (float)(strafe > 0.0 ? -45 : 45);
                } else if (forward < 0.0) {
                    yaw += (float)(strafe > 0.0 ? 45 : -45);
                }
                forward = 0.0;
                strafe = strafe > 0.0 ? 1.0 : -1.0;
            }
            player.field_70159_w = strafe * horizontalSpeed * Math.cos(Math.toRadians(yaw + 90.0f)) + forward * horizontalSpeed * Math.sin(Math.toRadians(yaw + 90.0f));
            player.field_70179_y = strafe * horizontalSpeed * Math.sin(Math.toRadians(yaw + 90.0f)) - forward * horizontalSpeed * Math.cos(Math.toRadians(yaw + 90.0f));
        }
    }

    private C03PacketPlayer buildMovementPacket() {
        EntityOtherPlayerMP fakePlayer = module.fakePlayer;
        double deltaX = fakePlayer.field_70165_t - module.lastReportedX;
        double reportedY = fakePlayer.func_174813_aQ().field_72338_b;
        double deltaY = reportedY - module.lastReportedY;
        double deltaZ = fakePlayer.field_70161_v - module.lastReportedZ;
        double deltaYaw = fakePlayer.field_70177_z - module.lastReportedYaw;
        double deltaPitch = fakePlayer.field_70125_A - module.lastReportedPitch;
        boolean positionChanged = deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ > 9.0E-4 || module.positionUpdateTicks >= 20;
        boolean rotationChanged = deltaYaw != 0.0 || deltaPitch != 0.0;
        C03PacketPlayer movementPacket;
        if (fakePlayer.field_70154_o != null) {
            movementPacket = this.buildLookOnlyPacket();
            positionChanged = false;
        } else if (rotationChanged) {
            movementPacket = positionChanged ? this.buildPositionLookPacket() : new C05PacketPlayerLook(fakePlayer.field_70177_z, fakePlayer.field_70125_A, fakePlayer.field_70122_E);
        } else {
            movementPacket = positionChanged ? this.buildPositionPacket() : new C03PacketPlayer(fakePlayer.field_70122_E);
        }
        ++module.positionUpdateTicks;
        if (positionChanged) {
            module.lastReportedX = fakePlayer.field_70165_t;
            module.lastReportedY = fakePlayer.func_174813_aQ().field_72338_b;
            module.lastReportedZ = fakePlayer.field_70161_v;
            module.positionUpdateTicks = 0;
        }
        if (rotationChanged) {
            module.lastReportedYaw = fakePlayer.field_70177_z;
            module.lastReportedPitch = fakePlayer.field_70125_A;
        }
        return movementPacket;
    }
}
