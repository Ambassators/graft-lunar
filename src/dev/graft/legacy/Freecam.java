package dev.graft.legacy;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Properties;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.network.Packet;
import net.minecraft.network.play.client.C02PacketUseEntity;
import net.minecraft.network.play.client.C07PacketPlayerDigging;
import net.minecraft.network.play.client.C08PacketPlayerBlockPlacement;
import org.lwjgl.input.Keyboard;

/** The 1.8.9 path of Vape 4.21 Freecam. CameraHooks supplies the four events instead of Vape's event bus. */
public final class Freecam {
    private static volatile Freecam current;
    private final FreecamLegacyController controller = new FreecamLegacyController(this);
    final EntityPlayerSP player;
    final WorldClient world;
    final boolean allowInteracting, moveFakePlayer, spawnFakePlayer;
    final double horizontalSpeed, verticalSpeed;
    EntityOtherPlayerMP fakePlayer;
    int fakeEntityId, positionUpdateTicks;
    double lastReportedX, lastReportedY, lastReportedZ;
    float lastReportedYaw, lastReportedPitch;
    boolean initializationPending = true, disableRequested;

    private Freecam(Minecraft mc) {
        player = mc.field_71439_g;
        world = mc.field_71441_e;
        Properties options = new Properties();
        File file = new File(System.getProperty("user.home"), "Library/Application Support/Graft/freecam.properties");
        if (file.isFile()) {
            try (InputStream in = Files.newInputStream(file.toPath())) {
                options.load(in);
            } catch (IOException | IllegalArgumentException error) {
                System.err.println("[Graft] Could not read freecam options: " + error);
            }
        }
        horizontalSpeed = speed(options, "speed");
        verticalSpeed = speed(options, "verticalSpeed");
        allowInteracting = Boolean.parseBoolean(options.getProperty("allowInteracting", "true"));
        spawnFakePlayer = Boolean.parseBoolean(options.getProperty("spawnFake", "true"));
        moveFakePlayer = spawnFakePlayer && Boolean.parseBoolean(options.getProperty("moveFake", "false"));
    }

    private static double speed(Properties options, String key) {
        try {
            double value = Double.parseDouble(options.getProperty(key, "3.0"));
            if (Double.isFinite(value)) return Math.round(Math.min(5, Math.max(1, value)) * 10) / 10.0;
        } catch (NumberFormatException ignored) {}
        return 3.0;
    }

    public static void preTick() {
        Minecraft mc = Minecraft.func_71410_x();
        boolean toggle = Keys.takeFreecamPress() && mc.field_71462_r == null && mc.field_71415_G;
        if (current != null && !current.sameSession(mc)) {
            current.completeDisable();
            return;
        }
        if (toggle) {
            if (current != null) {
                current.disableRequested = true;
            } else if (mc.field_71439_g != null && mc.field_71441_e != null && mc.field_71439_g.func_70089_S()) {
                try {
                    for (Class<?> type : new Class<?>[] {EntityLivingBase.class, EntityPlayerSP.class, NetHandlerPlayClient.class}) {
                        type.getDeclaredField("graft$freecamHooks");
                    }
                    current = new Freecam(mc);
                } catch (NoSuchFieldException | LinkageError | SecurityException error) {
                    System.err.println("[Graft] Cannot enable Freecam, incomplete bridge hooks: " + error);
                    return;
                }
            }
        }
        if (current != null) {
            try {
                current.controller.onTick();
            } catch (RuntimeException | LinkageError error) {
                System.err.println("[Graft] Freecam stopped: " + error);
                if (current != null) current.completeDisable();
            }
        }
    }

    private boolean sameSession(Minecraft mc) {
        return player == mc.field_71439_g && world == mc.field_71441_e;
    }

    public static void preLivingTravel(EntityLivingBase entity) {
        Freecam module = current;
        if (module != null && module.player == entity && module.fakePlayer != null) {
            module.controller.onPreLivingTravel();
        }
    }

    public static Packet send(NetHandlerPlayClient handler, Packet packet) {
        Freecam module = current;
        if (module == null || handler != module.player.field_71174_a || !module.sameSession(Minecraft.func_71410_x())) {
            return packet;
        }
        return module.controller.onPacketSend(packet);
    }

    public static boolean receive(NetHandlerPlayClient handler, Packet packet) {
        Freecam module = current;
        if (module == null || handler != module.player.field_71174_a) return false;
        Minecraft mc = Minecraft.func_71410_x();
        // The off-thread invocation must pass through to Minecraft's normal scheduling code.
        return mc.func_152345_ab() && module.sameSession(mc) && module.controller.onPacketReceive(handler, packet);
    }

    boolean sprintDown() {
        int key = Minecraft.func_71410_x().field_71474_y.field_151444_V.func_151463_i();
        return key < 0 ? Mice.isButtonDown(key + 100) : key > 0 && Keys.isKeyDown(key);
    }

    boolean shouldCancelPacket(Packet packet) {
        return !allowInteracting && (packet instanceof C02PacketUseEntity
                || packet instanceof C07PacketPlayerDigging || packet instanceof C08PacketPlayerBlockPlacement);
    }

    void spawnLegacyFakePlayer() {
        fakePlayer = PlayerSimulationUtil.copy(world, player);
        fakePlayer.field_70701_bs = 0;
        fakePlayer.field_70702_br = 0;
        fakePlayer.func_70031_b(false);
        positionUpdateTicks = player.field_175168_bP;
        lastReportedX = player.field_175172_bI;
        lastReportedY = player.field_175166_bJ;
        lastReportedZ = player.field_175167_bK;
        lastReportedYaw = player.field_175164_bL;
        lastReportedPitch = player.field_175165_bM;
        if (spawnFakePlayer) {
            do {
                fakeEntityId = -ThreadLocalRandom.current().nextInt(1, 100000);
            } while (world.func_73045_a(fakeEntityId) != null);
            fakePlayer.func_145769_d(fakeEntityId);
            world.func_73027_a(fakeEntityId, fakePlayer);
        }
        System.out.println("[Graft] Freecam on");
    }

    void updateLegacyFakePlayerMovement() {
        fakePlayer.field_70701_bs = 0;
        fakePlayer.field_70702_br = 0;
        if (moveFakePlayer && Minecraft.func_71410_x().field_71462_r == null) {
            if (Keys.isKeyDown(Keyboard.KEY_UP)) fakePlayer.field_70701_bs = 1;
            else if (Keys.isKeyDown(Keyboard.KEY_DOWN)) fakePlayer.field_70701_bs = -1;
            if (Keys.isKeyDown(Keyboard.KEY_LEFT)) fakePlayer.field_70702_br = 1;
            else if (Keys.isKeyDown(Keyboard.KEY_RIGHT)) fakePlayer.field_70702_br = -1;
        }
        PlayerSimulationUtil.tick(world, fakePlayer);
    }

    void completeDisable() {
        current = null;
        try {
            if (fakePlayer != null && sameSession(Minecraft.func_71410_x())) restorePlayerFromFake();
        } finally {
            player.field_70145_X = false;
            if (fakeEntityId != 0 && world.func_73045_a(fakeEntityId) == fakePlayer) {
                world.func_73028_b(fakeEntityId);
            }
            fakePlayer = null;
            System.out.println("[Graft] Freecam off");
        }
    }

    private void restorePlayerFromFake() {
        player.func_70107_b(fakePlayer.field_70165_t, fakePlayer.field_70163_u, fakePlayer.field_70161_v);
        player.field_70169_q = fakePlayer.field_70169_q;
        player.field_70167_r = fakePlayer.field_70167_r;
        player.field_70166_s = fakePlayer.field_70166_s;
        player.field_70142_S = player.field_175172_bI = fakePlayer.field_70165_t;
        player.field_70137_T = player.field_175166_bJ = fakePlayer.field_70163_u;
        player.field_70136_U = player.field_175167_bK = fakePlayer.field_70161_v;
        player.field_70177_z = player.field_175164_bL = fakePlayer.field_70177_z;
        player.field_70125_A = player.field_175165_bM = fakePlayer.field_70125_A;
        player.field_70126_B = fakePlayer.field_70126_B;
        player.field_70127_C = fakePlayer.field_70127_C;
        player.field_70122_E = fakePlayer.field_70122_E;
        player.func_70016_h(fakePlayer.field_70159_w, fakePlayer.field_70181_x, fakePlayer.field_70179_y);
        player.field_175168_bP = positionUpdateTicks;
    }
}
