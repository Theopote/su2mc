package com.su2mc;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.util.Identifier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SU2MC implements ModInitializer {
	public static final String MOD_ID = "su2mc";

	// This logger is used to write text to the console and the log file.
	// It is considered best practice to use your mod id as the logger's name.
	// That way, it's clear which mod wrote info, warnings, and errors.
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
	public static final SyncBridge BRIDGE = new SyncBridge();

	/** L02: wall-clock start of the current server tick (MSPT). */
	private static long serverTickStartedNanos;
	/** L26: monotonic real server tick id (advanced once per START_SERVER_TICK). */
	private static long serverTickSeq;

	@Override
	public void onInitialize() {
		// This code runs as soon as Minecraft is in a mod-load-ready state.
		// However, some things (like resources) may still be uninitialized.
		// Proceed with mild caution.

		SyncTool.initialize();
		ServerTickEvents.START_SERVER_TICK.register(server -> {
			serverTickStartedNanos = System.nanoTime();
			serverTickSeq++;
			// L25/L26: GC baseline + shared tick id at START (before world work).
			alignTickStart(BRIDGE, serverTickSeq);
			SyncBridge probe = SyncBridge.perfProbe();
			if (probe != null && probe != BRIDGE)
				alignTickStart(probe, serverTickSeq);
		});
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			long started = serverTickStartedNanos;
			BRIDGE.tick(server);
			if (started > 0L) {
				long elapsed = System.nanoTime() - started;
				recordServerMspt(BRIDGE, elapsed);
				// L13: GameTest perf probe receives the same full-tick wall clock.
				SyncBridge probe = SyncBridge.perfProbe();
				if (probe != null && probe != BRIDGE)
					recordServerMspt(probe, elapsed);
			}
		});
		ServerLifecycleEvents.SERVER_STOPPING.register(BRIDGE::stop);
		LOGGER.info("SU2MC local bridge ready");
	}

	public static Identifier id(String path) {
		return Identifier.of(MOD_ID, path);
	}

	public static long serverTickSeq() {
		return serverTickSeq;
	}

	private static void alignTickStart(SyncBridge bridge, long seq) {
		McPerfStats stats = bridge.perfStats();
		if (!stats.enabled()) return;
		stats.alignServerTick(seq);
	}

	/** L25: MSPT only — GC baseline already taken at START_SERVER_TICK. */
	private static void recordServerMspt(SyncBridge bridge, long elapsedNanos) {
		McPerfStats stats = bridge.perfStats();
		stats.recordNanos(McPerfStats.SERVER_MSPT, elapsedNanos);
		stats.noteSlowTick("server_mspt", elapsedNanos / 1_000_000.0, null);
	}
}
