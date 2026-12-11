package io.openchain.intelligence.memory;

import io.openchain.core.model.Address;
import io.openchain.core.model.Network;
import io.openchain.core.model.Token;
import io.openchain.intelligence.flow.InMemoryFlowStore;
import io.openchain.intelligence.flow.ValueFlow;
import io.openchain.intelligence.profile.WalletProfileService;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * MEASUREMENT PROBE (step 2 analysis, not a product test; not named *Test so it never runs in the build):
 * {@code mvn -pl oci-intelligence test -Dtest=FlowFootprintProbe}. Heap retained per flow, built like production objects
 * (a new id, hash, addresses and token per event), in the flow store alone and with the profiles of both parties.
 * SYNTHETIC values. Prints PROBE| lines.
 */
class FlowFootprintProbe {
    static final int N = 200_000;

    static long used() {
        for (int i = 0; i < 4; i++) { System.gc(); try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    static ValueFlow flow(Random r, int i, Address hot) {
        byte[] h = new byte[32]; r.nextBytes(h);
        String tx = HexFormat.of().formatHex(h);
        String other = "T" + Long.toString(r.nextLong() & Long.MAX_VALUE, 36) + Long.toString(r.nextLong() & Long.MAX_VALUE, 36);
        other = (other + "x".repeat(34)).substring(0, 34);
        Address counterparty = new Address(Network.TRON, other);
        Address self = new Address(Network.TRON, hot.value());               // a new Address per event, as decoded
        Token usdt = new Token(Network.TRON, "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t", "USDT", 6); // a new Token per event
        boolean in = i % 2 == 0;
        return new ValueFlow("tron:" + tx + ":0", Network.TRON, tx, Instant.ofEpochSecond(1_760_000_000L + i),
                in ? counterparty : self, in ? self : counterparty, usdt, BigInteger.valueOf(1_000_000L + r.nextInt(1_000_000_000)));
    }

    @Test void measure() {
        Address hot = new Address(Network.TRON, "THotWa11etExchangeLike00000000000"); // one very active exempt address
        Random r = new Random(42);
        long base = used();
        InMemoryFlowStore store = new InMemoryFlowStore();
        for (int i = 0; i < N; i++) store.add(flow(r, i, hot));
        long afterStore = used();
        System.out.printf("PROBE|flow store only: %d flows, %.0f bytes/flow, %.1f MB%n", N, (afterStore - base) / (double) N, (afterStore - base) / 1e6);

        Random r2 = new Random(7);
        long base2 = used();
        InMemoryFlowStore store2 = new InMemoryFlowStore();
        WalletProfileService profiles = new WalletProfileService(Clock.fixed(Instant.ofEpochSecond(1_770_000_000L), ZoneOffset.UTC));
        for (int i = 0; i < N; i++) { ValueFlow f = flow(r2, i, hot); store2.add(f); profiles.ingest(f); }
        long afterBoth = used();
        System.out.printf("PROBE|flow store + profiles of both parties: %.0f bytes/flow, %.1f MB, %d profiles%n",
                (afterBoth - base2) / (double) N, (afterBoth - base2) / 1e6, profiles.size());
        System.out.println("PROBE|keep alive " + store.size() + " " + store2.size());

        // a signal as produced by the detectors: 3 flow evidence items and a pattern item, title and summary text
        store = null; store2 = null; profiles = null; // released before measuring the next structure
        Random r3 = new Random(9);
        long base3 = used();
        var signals = new io.openchain.intelligence.detection.InMemorySignalRepository(1_000_000);
        int S = 100_000;
        for (int i = 0; i < S; i++) {
            ValueFlow f = flow(r3, i, hot);
            java.util.List<io.openchain.core.detection.Signal.Evidence> ev = new java.util.ArrayList<>();
            for (int k = 0; k < 3; k++) ev.add(new io.openchain.core.detection.Signal.Evidence("flow", "received: " + f.from().value() + " -> "
                    + f.to().value() + " 1,234.56 USDT", f.txHash(), "chain:tron", f.timestamp()));
            ev.add(new io.openchain.core.detection.Signal.Evidence("pattern", "95% of 12,345.67 USDT received forwarded within 12 minutes",
                    f.txHash(), "fast-forwarding@1", f.timestamp()));
            signals.saveIfAbsent(new io.openchain.core.detection.Signal("sig_" + Long.toHexString(r3.nextLong()) + Long.toHexString(r3.nextLong()),
                    io.openchain.core.detection.SignalType.FAST_FORWARDING, new Address(Network.TRON, f.to().value()), f.txHash(),
                    io.openchain.core.detection.Severity.MEDIUM, 0.8, io.openchain.core.detection.Signal.EvidenceLevel.RISK_SIGNAL, ev,
                    "fast-forwarding@1", f.timestamp(), "Fast forwarding",
                    "Forwarded 95% of the 12,345.67 USDT it received to 2 addresses within 12 minutes."));
        }
        long afterSignals = used();
        System.out.printf("PROBE|signal store: %d signals, %.0f bytes/signal, %.1f MB (size %d)%n", S,
                (afterSignals - base3) / (double) S, (afterSignals - base3) / 1e6, signals.size());
    }
}
