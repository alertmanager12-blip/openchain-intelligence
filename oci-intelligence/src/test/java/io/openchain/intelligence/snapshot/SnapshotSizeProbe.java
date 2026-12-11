package io.openchain.intelligence.snapshot;

import io.openchain.core.detection.Severity;
import io.openchain.core.detection.Signal;
import io.openchain.core.detection.SignalType;
import io.openchain.core.model.Address;
import io.openchain.core.model.Network;
import io.openchain.core.model.Token;
import io.openchain.intelligence.IntelligencePipeline;
import io.openchain.intelligence.detection.DetectionConfig;
import io.openchain.intelligence.flow.ValueFlow;
import io.openchain.intelligence.memory.SeenAddresses;
import io.openchain.intelligence.risk.ScoringConfig;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * MEASUREMENT PROBE (ADR-0024 step 3d, design § 6; not a product test, not named *Test so it never runs in the build):
 * {@code mvn -pl oci-intelligence test -Dtest=SnapshotSizeProbe -DargLine=-Xmx6g}. Fills a working set up to the
 * production caps (400,000 flows, about 300,000 profiles, 150,000 signals) with SYNTHETIC traffic, then times the
 * snapshot write, read and install and reports its size. An upper bound for sizing, NOT a measurement at real volume.
 * Prints PROBE| lines.
 */
class SnapshotSizeProbe {
    static final int FLOWS = 400_000, ADDRESSES = 300_000, SIGNALS = 150_000;
    static final Instant T0 = Instant.parse("2026-11-15T00:00:00Z");

    static long used() {
        for (int i = 0; i < 3; i++) { System.gc(); try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    /** Random-looking addresses, as on chain (they differ from the first characters: sorting cost is realistic). */
    static Address addr(int i) {
        long h1 = mix(i * 0x9E3779B97F4A7C15L + 1), h2 = mix(h1 ^ 0xC2B2AE3D27D4EB4FL), h3 = mix(h2 + i);
        return new Address(Network.ETHEREUM, "0x%016x%016x%08x".formatted(h1, h2, (int) h3));
    }

    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    @Test void measure() throws Exception {
        Clock clock = Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC);
        IntelligencePipeline p = IntelligencePipeline.inMemory(DetectionConfig.defaults(), ScoringConfig.defaults(), clock);
        Token usdt = new Token(Network.ETHEREUM, "0xdac17f958d2ee523a2206206994597c13d831ec7", "USDT", 6);
        Token eth = Token.nativeOf(Network.ETHEREUM);
        Random r = new Random(42);
        long t = System.nanoTime();
        for (int i = 0; i < FLOWS; i++) {
            byte[] h = new byte[32];
            r.nextBytes(h);
            String tx = "0x" + HexFormat.of().formatHex(h);
            // skewed: a few hubs, many addresses seen a handful of times
            int a = r.nextInt(10) == 0 ? r.nextInt(500) : r.nextInt(ADDRESSES), b = r.nextInt(ADDRESSES);
            if (a == b) b = (b + 1) % ADDRESSES;
            p.onFlow(new ValueFlow("ethereum:" + tx + ":0", Network.ETHEREUM, tx, T0.plusMillis(i * 216L), addr(a), addr(b),
                    i % 3 == 0 ? eth : usdt, BigInteger.valueOf(1_000_000L + r.nextInt(2_000_000_000))));
        }
        long fillMs = (System.nanoTime() - t) / 1_000_000;
        int natural = p.signals().size();
        for (int i = 0; p.signals().size() < SIGNALS; i++) {
            Address w = addr(r.nextInt(ADDRESSES));
            p.signals().saveIfAbsent(new Signal("probe-" + i, SignalType.values()[i % SignalType.values().length], w, "0x%064x".formatted(i),
                    Severity.MEDIUM, 0.7, Signal.EvidenceLevel.ANOMALY,
                    List.of(new Signal.Evidence("flow", "received 1,234.5 USDT then sent 1,230 USDT 4 minutes later", "ethereum:0x%064x:0".formatted(i),
                            "oci-intelligence", T0.plusSeconds(i))), "fast-forwarding@1", T0.plusSeconds(i), "Fast forwarding",
                    "Received then forwarded most of it within minutes"));
        }
        SeenAddresses seen = new SeenAddresses(1L << 28); // production default size
        for (int i = 0; i < ADDRESSES; i++) seen.add(addr(i));
        var observation = new WorkingSetSnapshot.Observation(seen, Map.of(Network.ETHEREUM, T0), Map.of(Network.ETHEREUM, 19_000_000L));
        int scores = p.scoring().repository().all().values().stream().mapToInt(List::size).sum();
        System.out.printf("PROBE|working set: %d flows, %d profiles, %d signals (%d from detection, rest synthetic), %d score entries; fill %d s%n",
                p.flows().size(), p.profiles().size(), p.signals().size(), natural, scores, fillMs / 1000);
        long heap = used();
        System.out.printf("PROBE|heap after fill: %.0f MB%n", heap / 1e6);

        // size and time of each section
        {
            var sink = new java.io.OutputStream() { long n; @Override public void write(int b) { n++; } @Override public void write(byte[] b, int o, int l) { n += l; } };
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(sink, 1 << 16));
            long s0 = System.nanoTime();
            p.profiles().writeSnapshot(out); out.flush();
            System.out.printf("PROBE|section profiles: %.1f MB, %d ms%n", sink.n / 1e6, (System.nanoTime() - s0) / 1_000_000); sink.n = 0; s0 = System.nanoTime();
            for (ValueFlow f : p.flows().all()) RecordCodecs.writeFlow(out, f);
            out.flush();
            System.out.printf("PROBE|section flows: %.1f MB, %d ms%n", sink.n / 1e6, (System.nanoTime() - s0) / 1_000_000); sink.n = 0; s0 = System.nanoTime();
            for (Signal x : p.signals().findAll()) RecordCodecs.writeSignal(out, x);
            out.flush();
            System.out.printf("PROBE|section signals: %.1f MB, %d ms%n", sink.n / 1e6, (System.nanoTime() - s0) / 1_000_000); sink.n = 0; s0 = System.nanoTime();
            for (var l : p.scoring().repository().all().values()) {
                for (var x : l) RecordCodecs.writeScore(out, x);
            }
            out.flush();
            System.out.printf("PROBE|section scores: %.1f MB, %d ms%n", sink.n / 1e6, (System.nanoTime() - s0) / 1_000_000); sink.n = 0; s0 = System.nanoTime();
            seen.writeTo(out); out.flush();
            System.out.printf("PROBE|section seen filter: %.1f MB, %d ms%n", sink.n / 1e6, (System.nanoTime() - s0) / 1_000_000);
        }
        // cost of the sorts alone (same comparators as write())
        for (int k = 0; k < 3; k++) {
            var addrs = new java.util.ArrayList<>(p.scoring().repository().all().keySet());
            java.util.Collections.shuffle(addrs, new Random(k));
            long c0 = System.nanoTime();
            var tm = new java.util.TreeMap<Address, Integer>(java.util.Comparator.comparing((Address x) -> x.network().id()).thenComparing(Address::value));
            for (Address x : addrs) tm.put(x, 1);
            long c1 = System.nanoTime();
            addrs.sort(java.util.Comparator.comparing((Address x) -> x.network().id()).thenComparing(Address::value));
            long c2 = System.nanoTime();
            java.util.Collections.shuffle(addrs, new Random(k));
            long c3 = System.nanoTime();
            addrs.sort(java.util.Comparator.comparing(Address::value));
            long c4 = System.nanoTime();
            System.out.printf("PROBE|sort %d addresses: TreeMap %d ms, list (network+value) %d ms, list (value) %d ms%n",
                    tm.size(), (c1 - c0) / 1_000_000, (c2 - c1) / 1_000_000, (c4 - c3) / 1_000_000);
        }
        // full write without disk (CPU only), and the sorts done by write()
        for (int k = 0; k < 2; k++) {
            var nul = new java.io.OutputStream() { @Override public void write(int b) {} @Override public void write(byte[] b, int o, int l) {} };
            long n0 = System.nanoTime();
            WorkingSetSnapshot.write(new DataOutputStream(new BufferedOutputStream(nul, 1 << 16)), p, new WorkingSetSnapshot.Header("probe", T0, Map.of()), observation);
            System.out.printf("PROBE|full write to a null stream (no disk): %d ms%n", (System.nanoTime() - n0) / 1_000_000);
        }
        {
            long f0 = System.nanoTime();
            var fl = new java.util.ArrayList<>(p.flows().all());
            fl.sort(io.openchain.intelligence.flow.FlowOrder.CHRONOLOGICAL);
            System.out.printf("PROBE|sort flows: %d ms%n", (System.nanoTime() - f0) / 1_000_000);
        }
        Path file = Files.createTempFile("oci-probe-", ".snapshot");
        try {
            for (int run = 1; run <= 2; run++) {
                long w0 = System.nanoTime();
                try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 1 << 16))) {
                    WorkingSetSnapshot.write(out, p, new WorkingSetSnapshot.Header("probe", T0, Map.of()), observation);
                }
                long writeMs = (System.nanoTime() - w0) / 1_000_000;
                long size = Files.size(file);
                long r0 = System.nanoTime();
                WorkingSetSnapshot.Contents c;
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
                    c = WorkingSetSnapshot.read(in);
                }
                long readMs = (System.nanoTime() - r0) / 1_000_000;
                IntelligencePipeline fresh = IntelligencePipeline.inMemory(DetectionConfig.defaults(), ScoringConfig.defaults(), clock);
                long i0 = System.nanoTime();
                WorkingSetSnapshot.install(c, fresh);
                long installMs = (System.nanoTime() - i0) / 1_000_000;
                System.out.printf("PROBE|run %d: size %.1f MB (filter %.1f MB), write to local file %d ms, read %d ms, install %d ms%n",
                        run, size / 1e6, seen.sizeBytes() / 1e6, writeMs, readMs, installMs);
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
