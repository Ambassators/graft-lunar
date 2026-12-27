package net.minecraft.network.play.client;

/** Compile-time shape only. */
public class C03PacketPlayer implements net.minecraft.network.Packet {
	public C03PacketPlayer(boolean ground) {}
	public static class C04PacketPlayerPosition extends C03PacketPlayer {
		public C04PacketPlayerPosition(double x, double y, double z, boolean ground) { super(ground); }
	}
	public static class C05PacketPlayerLook extends C03PacketPlayer {
		public C05PacketPlayerLook(float yaw, float pitch, boolean ground) { super(ground); }
	}
	public static class C06PacketPlayerPosLook extends C03PacketPlayer {
		public C06PacketPlayerPosLook(double x, double y, double z, float yaw, float pitch, boolean ground) { super(ground); }
	}
}
