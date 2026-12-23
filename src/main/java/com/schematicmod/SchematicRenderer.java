package com.schematicmod;

import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.minecraft.block.BlockState;
import net.minecraft.client.render.command.OrderedRenderCommandQueue;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Vec3d;

import java.util.Arrays;

public final class SchematicRenderer {
	private SchematicRenderer() {}

	private static final int FULL_BRIGHT = 0xF000F0;
	private static long[] order = new long[0];

	// Auto-throttle: if frames get slow, draw fewer blocks until it recovers (not used on Max quality)
	private static long lastFrameNanos;
	private static double frameEmaMs = 16;
	private static double scale = 1.0;

	public static void render(WorldRenderContext ctx) {
		long nowF = System.nanoTime();
		double dtMs = (nowF - lastFrameNanos) / 1e6;
		lastFrameNanos = nowF;
		if (dtMs < 250) { // ignore long gaps (menus, loading, schematic out of view)
			frameEmaMs = frameEmaMs * 0.8 + dtMs * 0.2;
			if (frameEmaMs > 22) scale = Math.max(0.4, scale * 0.95);
			else if (frameEmaMs < 15) scale = Math.min(1.0, scale * 1.015);
		}

		LoadedSchematic s = SchematicManager.current;
		if (s == null || !SchematicManager.isDrawn()) {
			if (s == null) GhostExtras.clear();
			return;
		}

		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null || mc.gameRenderer == null) return;
		if (!SchematicManager.dimensionMatches(mc.world)) return;

		MatrixStack m = ctx.matrices();
		VertexConsumerProvider vc = ctx.consumers();
		if (vc == null) return;
		// Camera-relative world rendering starts from an identity stack, so a fresh one is equivalent.
		if (m == null) m = new MatrixStack();
		OrderedRenderCommandQueue queue = ctx.commandQueue();

		Vec3d cam = mc.gameRenderer.getCamera().getCameraPos();
		double rd = SchematicManager.renderDistance;
		double rd2 = rd * rd;
		GhostExtras.render(s, m, queue, ctx.worldState().cameraRenderState, cam);
		int ox = SchematicManager.ox, oy = SchematicManager.oy, oz = SchematicManager.oz;

		// Whole schematic out of range?
		double bx = Math.max(Math.max(ox - cam.x, cam.x - (ox + s.sx)), 0);
		double by = Math.max(Math.max(oy - cam.y, cam.y - (oy + s.sy)), 0);
		double bz = Math.max(Math.max(oz - cam.z, cam.z - (oz + s.sz)), 0);
		if (bx * bx + by * by + bz * bz > rd2) return;

		// View cone (cheap stand-in for a frustum), used to skip whole sections behind / beside the camera
		boolean cull = false;
		double fx = 0, fy = 0, fz = 0, limit = 0;
		if (mc.player != null) {
			double yaw = Math.toRadians(mc.player.getYaw());
			double pitch = Math.toRadians(mc.player.getPitch());
			fx = -Math.sin(yaw) * Math.cos(pitch);
			fy = -Math.sin(pitch);
			fz = Math.cos(yaw) * Math.cos(pitch);
			if (mc.options.getPerspective().isFrontView()) { fx = -fx; fy = -fy; fz = -fz; }
			double fov = Math.toRadians(mc.options.getFov().getValue());
			double aspect = (double) mc.getWindow().getFramebufferWidth() / Math.max(1, mc.getWindow().getFramebufferHeight());
			double halfDiag = Math.atan(Math.tan(fov / 2) * Math.sqrt(1 + aspect * aspect));
			limit = halfDiag + Math.toRadians(14);
			cull = limit < Math.toRadians(170);
		}

		// Pick visible sections, nearest first
		int nSec = s.secStart.length - 1;
		if (order.length < nSec) order = new long[nSec];
		int nVis = 0;
		int per = s.secY * s.secZ;
		for (int k = 0; k < nSec; k++) {
			if (s.secStart[k] == s.secStart[k + 1]) continue;
			int kx = k / per, rem = k % per, ky = rem / s.secZ, kz = rem % s.secZ;
			int wx = Math.min(16, s.sx - kx * 16), wy = Math.min(16, s.sy - ky * 16), wz = Math.min(16, s.sz - kz * 16);
			double cx = ox + kx * 16 + wx * 0.5 - cam.x;
			double cy = oy + ky * 16 + wy * 0.5 - cam.y;
			double cz = oz + kz * 16 + wz * 0.5 - cam.z;
			double r = 0.5 * Math.sqrt(wx * wx + wy * wy + wz * wz);
			double dist = Math.sqrt(cx * cx + cy * cy + cz * cz);
			if (dist - r > rd) continue;
			if (cull && dist > r + 3) {
				double cosA = (fx * cx + fy * cy + fz * cz) / dist;
				double ang = Math.acos(Math.max(-1, Math.min(1, cosA)));
				double margin = Math.asin(Math.min(1, r / dist));
				if (ang > limit + margin) continue;
			}
			order[nVis++] = (((long) (dist * 64)) << 32) | k;
		}
		Arrays.sort(order, 0, nVis);

		// Lighting source
		int[] lights = null;
		if (SchematicManager.lightMode == 0) lights = s.light;
		else if (SchematicManager.lightMode == 1) lights = s.worldLight != null ? s.worldLight : s.light;

		// Spawn / despawn animation
		long now = System.nanoTime();
		boolean anim = now < SchematicManager.animEndNanos;
		double t = (now - SchematicManager.animStartNanos) / 1e9;
		boolean rev = SchematicManager.animReverse;
		double wave = SchematicManager.waveSeconds(s);

		// LOD thresholds scale with render distance: full detail out to 35%, half out to 65%, quarter beyond.
		double lodMid = rd * 0.35, lodFar = rd * 0.65;
		double lodMidD2 = lodMid * lodMid, lodFarD2 = lodFar * lodFar;

		int budget = SchematicManager.BUDGETS[SchematicManager.quality];
		if (budget != Integer.MAX_VALUE) budget = Math.max(20_000, (int) (budget * scale));
		int drawn = 0;
		BlockRenderManager brm = mc.getBlockRenderManager();

		for (int v = 0; v < nVis; v++) {
			int k = (int) (order[v] & 0xFFFFFFFFL);
			int a = s.secStart[k], b = s.secStart[k + 1];
			if (v > 0 && drawn + (b - a) > budget) break;
			drawn += b - a;
			for (int i = a; i < b; i++) {
				double dx = ox + s.xs[i] - cam.x;
				double dy = oy + s.ys[i] - cam.y;
				double dz = oz + s.zs[i] - cam.z;
				double ex = dx + 0.5, ey = dy + 0.5, ez = dz + 0.5;
				double d2 = ex * ex + ey * ey + ez * ez;
				if (d2 > rd2) continue;

				// Level of detail: draw every block up close, then thin distant ones out instead of dropping
				// whole sections once the budget runs out. Each block's "keep" bit is fixed by its own index, so
				// the same blocks drop out every frame (no flicker) and the shape stays recognisable, just sparser.
				if (d2 > lodFarD2) {
					if ((lodHash(i) & 3) != 0) continue; // far: keep 1 in 4
				} else if (d2 > lodMidD2) {
					if ((lodHash(i) & 1) != 0) continue; // mid: keep 1 in 2
				}

				int light = lights == null ? FULL_BRIGHT : lights[i];

				if (anim) {
					double p = progress(s, i, t, wave, rev);
					if (p <= 0) continue;
					if (p < 1) {
						float sc = (float) Math.max(0.0, easeOutBack(p));
						m.push();
						m.translate(ex, ey - (1 - p) * 0.8, ez);
						m.scale(sc, sc, sc);
						m.translate(-0.5, -0.5, -0.5);
						draw(brm, s.states[i], m, vc, queue, FULL_BRIGHT);
						m.pop();
						continue;
					}
				}
				// Two tricks so the ghost always beats a real block sitting in the same spot:
				//  1) grow the block a hair, which separates faces that lie on the edge of the block cell
				//     (full blocks, slab bottoms, ...)
				//  2) nudge it toward the camera, which separates faces INSIDE the cell
				//     (stair steps, slab tops, glass panes, fences, ...)
				// Both have to widen with distance because depth precision drops quickly the further away you look.
				double dist = Math.sqrt(ex * ex + ey * ey + ez * ez);
				double eps = Math.min(0.015, 0.0015 + 0.00006 * dist);
				double shift = Math.min(0.25, 0.003 + 3.0e-6 * dist * dist);
				double k2 = dist > 1e-6 ? shift / dist : 0;
				float sc = (float) (1 + 2 * eps);
				m.push();
				m.translate(dx - eps - ex * k2, dy - eps - ey * k2, dz - eps - ez * k2);
				m.scale(sc, sc, sc);
				draw(brm, s.states[i], m, vc, queue, light);
				m.pop();
			}
		}
	}

	/**
	 * Glass, ice and other see-through blocks go on the command queue, which draws them in step with the ghost's
	 * entities and chests. Drawn immediately, they could hide whatever is behind them.
	 */
	private static void draw(BlockRenderManager brm, BlockState state, MatrixStack m, VertexConsumerProvider vc,
	                         OrderedRenderCommandQueue queue, int light) {
		if (state.isOpaque()) brm.renderBlockAsEntity(state, m, vc, light, OverlayTexture.DEFAULT_UV);
		else queue.submitBlock(m, state, light, OverlayTexture.DEFAULT_UV, 0);
	}

	/** 0 = not there yet, 1 = fully formed. Builds from the bottom up with a swirl from the middle outward. */
	private static double progress(LoadedSchematic s, int i, double t, double wave, boolean rev) {
		double ny = s.ys[i] / (double) Math.max(1, s.sy - 1);
		double rx = (s.xs[i] - (s.sx - 1) * 0.5) / Math.max(1.0, s.sx * 0.5);
		double rz = (s.zs[i] - (s.sz - 1) * 0.5) / Math.max(1.0, s.sz * 0.5);
		double rad = Math.min(1.0, Math.sqrt(rx * rx + rz * rz) / 1.4142);
		double jitter = ((i * 0x9E3779B1) >>> 24) / 255.0 * 0.1;
		double norm = 0.7 * ny + 0.3 * rad + jitter;
		if (rev) norm = 1.1 - norm;
		double p = (t - norm * wave) / SchematicManager.POP;
		p = p < 0 ? 0 : (p > 1 ? 1 : p);
		return rev ? 1 - p : p;
	}

	private static int lodHash(int i) {
		return (i * 0x9E3779B1) >>> 28;
	}

	private static double easeOutBack(double p) {
		double c1 = 1.70158, c3 = c1 + 1;
		double q = p - 1;
		return 1 + c3 * q * q * q + c1 * q * q;
	}
}
