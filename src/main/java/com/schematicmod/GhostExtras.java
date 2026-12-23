package com.schematicmod;

import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BeaconBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.block.entity.BeaconBlockEntityRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRenderManager;
import net.minecraft.client.render.block.entity.state.BlockEntityRenderState;
import net.minecraft.client.render.command.OrderedRenderCommandQueue;
import net.minecraft.client.render.entity.EntityRenderManager;
import net.minecraft.client.render.entity.state.EntityRenderState;
import net.minecraft.client.render.state.CameraRenderState;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.decoration.BlockAttachedEntity;
import net.minecraft.nbt.*;
import net.minecraft.registry.Registries;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.LightType;

import java.util.*;

/** Everything that is not a plain block model: block entities (chests, signs, ...), entities and beacon beams. */
public final class GhostExtras {
	private GhostExtras() {}

	private static final int FULL_BRIGHT = 0xF000F0;

	private record Tile(BlockEntity be, int light) {}
	private record Ent(Entity entity, double x, double y, double z, int light) {}

	private static final List<Tile> tiles = new ArrayList<>();
	private static final List<Ent> ents = new ArrayList<>();
	private static LoadedSchematic builtFor;
	private static ClientWorld builtWorld;
	private static int bx, by, bz;

	/** Drop the cached objects so an unloaded world or schematic can be garbage collected. */
	public static void clear() {
		tiles.clear();
		ents.clear();
		builtFor = null;
		builtWorld = null;
	}

	public static void render(LoadedSchematic s, MatrixStack m, OrderedRenderCommandQueue queue,
	                          CameraRenderState camState, Vec3d cam) {
		MinecraftClient mc = MinecraftClient.getInstance();
		ClientWorld w = mc.world;
		int ox = SchematicManager.ox, oy = SchematicManager.oy, oz = SchematicManager.oz;
		// Block entities have a fixed position, so rebuild when the ghost moves, rotates or changes world.
		if (s != builtFor || w != builtWorld || ox != bx || oy != by || oz != bz) {
			clear();
			builtFor = s; builtWorld = w; bx = ox; by = oy; bz = oz;
			build(s, w);
		}
		// They appear once the pop-in animation has finished, and vanish as soon as a despawn starts.
		if (System.nanoTime() < SchematicManager.animEndNanos) return;

		double rd = SchematicManager.renderDistance, rd2 = rd * rd;
		float tick = mc.getRenderTickCounter().getTickProgress(false);

		BlockEntityRenderManager blockRenderer = mc.getBlockEntityRenderDispatcher();
		for (Iterator<Tile> it = tiles.iterator(); it.hasNext(); ) {
			Tile t = it.next();
			BlockPos p = t.be.getPos();
			double dx = p.getX() - cam.x, dy = p.getY() - cam.y, dz = p.getZ() - cam.z;
			if (dx * dx + dy * dy + dz * dz > rd2) continue;
			m.push();
			try {
				BlockEntityRenderState state = blockRenderer.getRenderState(t.be, tick, null);
				if (state != null) {
					state.lightmapCoordinates = light(w, p, t.light);
					double k = nudge(dx + 0.5, dy + 0.5, dz + 0.5);
					m.translate(dx - (dx + 0.5) * k, dy - (dy + 0.5) * k, dz - (dz + 0.5) * k);
					blockRenderer.render(state, m, queue, camState);
				}
			} catch (Exception e) {
				it.remove(); // a renderer that can't cope with a ghost is skipped, not fatal
			} finally {
				m.pop();
			}
		}

		EntityRenderManager entityRenderer = mc.getEntityRenderDispatcher();
		for (Iterator<Ent> it = ents.iterator(); it.hasNext(); ) {
			Ent g = it.next();
			double dx = g.x - cam.x, dy = g.y - cam.y, dz = g.z - cam.z;
			if (dx * dx + dy * dy + dz * dz > rd2) continue;
			m.push();
			try {
				// Ghost entities never tick, so a moving partial tick would replay the same 1/20 s over and over (jitter).
				EntityRenderState state = entityRenderer.getAndUpdateRenderState(g.entity, 0f);
				state.light = light(w, BlockPos.ofFloored(g.x, g.y, g.z), g.light);
				state.shadowPieces.clear();
				double k = nudge(dx, dy, dz);
				entityRenderer.render(state, camState, dx - dx * k, dy - dy * k, dz - dz * k, m, queue);
			} catch (Exception e) {
				it.remove();
			} finally {
				m.pop();
			}
		}

		float spin = Math.floorMod(w.getTime(), 40L) + tick;
		for (LoadedSchematic.Beam b : s.beams) {
			double dx = ox + b.x() - cam.x, dy = oy + b.y() - cam.y, dz = oz + b.z() - cam.z;
			if (dx * dx + dz * dz > rd2) continue; // beams are tall: only horizontal distance matters
			m.push();
			m.translate(dx, dy, dz);
			int from = 0;
			for (int i = 0; i < b.colors().length; i++) {
				int height = i == b.colors().length - 1 ? 2048 : b.heights()[i];
				BeaconBlockEntityRenderer.renderBeam(m, queue, BeaconBlockEntityRenderer.BEAM_TEXTURE,
						1.0f, spin, from, height, b.colors()[i], 0.2f, 0.25f);
				from += b.heights()[i];
			}
			m.pop();
		}
	}

	/**
	 * Ghost blocks are grown and pulled toward the camera (see SchematicRenderer). Pull everything else the same
	 * amount, or the blocks poke through item frames and paintings. Returns the fraction of the way to the camera.
	 */
	private static double nudge(double x, double y, double z) {
		double dist = Math.sqrt(x * x + y * y + z * z);
		if (dist < 1e-6) return 0;
		double eps = Math.min(0.015, 0.0015 + 0.00006 * dist);
		double shift = Math.min(0.25, 0.003 + 3.0e-6 * dist * dist);
		return (shift + eps) / dist;
	}

	private static int light(ClientWorld w, BlockPos pos, int simulated) {
		if (SchematicManager.lightMode == 2) return FULL_BRIGHT;
		if (SchematicManager.lightMode == 0) return simulated;
		return (w.getLightLevel(LightType.SKY, pos) << 20) | (w.getLightLevel(LightType.BLOCK, pos) << 4);
	}

	private static void build(LoadedSchematic s, ClientWorld w) {
		for (LoadedSchematic.TileData t : s.tiles) {
			try {
				BlockPos pos = new BlockPos(bx + t.x(), by + t.y(), bz + t.z());
				BlockState st = t.state();
				if (!(st.getBlock() instanceof BlockEntityProvider provider)) continue;
				BlockEntity be = provider.createBlockEntity(pos, st);
				if (be == null || be instanceof BeaconBlockEntity) continue; // beams are drawn separately
				if (t.nbt() != null) {
					NbtCompound nbt = compound(t.nbt());
					nbt.put("id", NbtString.of(String.valueOf(Registries.BLOCK_ENTITY_TYPE.getId(be.getType()))));
					BlockEntity loaded = BlockEntity.createFromNbt(pos, st, nbt, w.getRegistryManager());
					if (loaded != null) be = loaded;
				}
				be.setWorld(w);
				tiles.add(new Tile(be, t.light()));
			} catch (Exception ignored) {}
		}

		BlockRotation rotation = BlockRotation.values()[s.turns & 3]; // NONE, CW 90, 180, CCW 90
		for (LoadedSchematic.EntityData d : s.entities) {
			try {
				double x = bx + d.x(), y = by + d.y(), z = bz + d.z();
				NbtCompound nbt = compound(d.nbt());
				place(nbt, x, y, z);
				Entity e = EntityType.loadEntityWithPassengers(nbt, w, SpawnReason.LOAD, entity -> entity);
				if (e != null) add(e, rotation, x, y, z, d.light());
			} catch (Exception ignored) {}
		}
	}

	/** Saved positions point at wherever the schematic was copied from: replace them with the ghost's. */
	private static void place(NbtCompound nbt, double x, double y, double z) {
		NbtList pos = new NbtList();
		pos.add(NbtDouble.of(x));
		pos.add(NbtDouble.of(y));
		pos.add(NbtDouble.of(z));
		nbt.put("Pos", pos);
		BlockPos b = BlockPos.ofFloored(x, y, z);
		nbt.put("block_pos", new NbtIntArray(new int[]{b.getX(), b.getY(), b.getZ()}));
		nbt.put("TileX", NbtInt.of(b.getX()));
		nbt.put("TileY", NbtInt.of(b.getY()));
		nbt.put("TileZ", NbtInt.of(b.getZ()));
	}

	private static void add(Entity e, BlockRotation rotation, double x, double y, double z, int light) {
		float yaw = e.applyRotation(rotation); // also turns item frames and paintings
		if (e instanceof BlockAttachedEntity a) {
			BlockPos b = a.getAttachedBlockPos();
			e.setPosition(b.getX() + 0.5, b.getY() + 0.5, b.getZ() + 0.5);
			// even-sized paintings are centred between blocks, so nudge back if we landed one block off
			long ex = Math.round(x - e.getX()), ey = Math.round(y - e.getY()), ez = Math.round(z - e.getZ());
			if (ex != 0 || ey != 0 || ez != 0) {
				e.setPosition(b.getX() + 0.5 + ex, b.getY() + 0.5 + ey, b.getZ() + 0.5 + ez);
			}
			x = e.getX(); y = e.getY(); z = e.getZ();
		} else {
			e.setPosition(x, y, z);
			e.setYaw(yaw);
			if (e instanceof LivingEntity living) {
				living.setBodyYaw(yaw);
				living.setHeadYaw(yaw);
				living.lastBodyYaw = yaw;
				living.lastHeadYaw = yaw;
			}
		}
		e.resetPosition(); // nothing ticks these, so "last tick" values must match the current ones
		ents.add(new Ent(e, x, y, z, light));
		for (Entity rider : e.getPassengerList()) {
			e.updatePassengerPosition(rider);
			add(rider, rotation, rider.getX(), rider.getY(), rider.getZ(), light);
		}
	}

	// ---- our plain-Java NBT -> Minecraft NBT ----

	private static NbtCompound compound(Map<String, Object> map) {
		NbtCompound c = new NbtCompound();
		for (Map.Entry<String, Object> e : map.entrySet()) {
			NbtElement v = element(e.getValue());
			if (v != null) c.put(e.getKey(), v);
		}
		return c;
	}

	private static NbtElement element(Object o) {
		if (o instanceof Byte v) return NbtByte.of(v);
		if (o instanceof Short v) return NbtShort.of(v);
		if (o instanceof Integer v) return NbtInt.of(v);
		if (o instanceof Long v) return NbtLong.of(v);
		if (o instanceof Float v) return NbtFloat.of(v);
		if (o instanceof Double v) return NbtDouble.of(v);
		if (o instanceof String v) return NbtString.of(v);
		if (o instanceof byte[] v) return new NbtByteArray(v);
		if (o instanceof int[] v) return new NbtIntArray(v);
		if (o instanceof long[] v) return new NbtLongArray(v);
		if (o instanceof Map) return compound(Nbt.map(o));
		if (o instanceof List) {
			NbtList l = new NbtList();
			for (Object item : Nbt.list(o)) {
				NbtElement v = element(item);
				if (v != null) l.add(v);
			}
			return l;
		}
		return null;
	}
}
