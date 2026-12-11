package io.openchain.app.probe;

import io.openchain.app.ApiTestSupport;
import io.openchain.app.OciApplication;
import io.openchain.app.analysis.InvestigationService;
import io.openchain.app.chain.ChainIngestionService;
import io.openchain.app.labels.LabelCatalog;
import io.openchain.core.detection.Signal;
import io.openchain.core.model.Address;
import io.openchain.core.model.Network;
import io.openchain.core.model.Token;
import io.openchain.intelligence.IntelligencePipeline;
import io.openchain.intelligence.detection.DetectionConfig;
import io.openchain.intelligence.flow.ValueFlow;
import io.openchain.intelligence.label.AddressLabel;
import io.openchain.intelligence.label.LabelCategory;
import io.openchain.intelligence.risk.ScoringConfig;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * SYNTHETIC DATA ONLY: an exploratory probe for
 * docs/CHAIN_SENTINEL_INVESTIGATION_INTELLIGENCE.md, not a product test.
 * Not named *Test, so it never runs in the normal build:
 * {@code mvn -pl oci-app test -Dtest=InvestigationScenarioProbe}.
 * It records what ChainSentinel actually detects on a scripted laundering-like
 * scenario (lines starting with PROBE|).
 */
class InvestigationScenarioProbe {
    static final Token USDT = new Token(Network.POLYGON, "0xc2132d05d31c914a87c6611c10748aeb04b58e8f", "USDT", 6);
    static int seq = 0;

    static Address w(String tag) { // synthetic addresses: 0x5y + tag, zero padded
        String hex = tag.chars().mapToObj(c -> String.format("%02x", c)).collect(Collectors.joining());
        return new Address(Network.POLYGON, "0x" + ("5e" + hex + "0".repeat(40)).substring(0, 40));
    }

    static ValueFlow f(Address from, Address to, String usdt, Instant at) {
        String id = "0xsyn" + (++seq);
        return new ValueFlow("polygon:" + id + ":0", Network.POLYGON, id, at, from, to, USDT,
                new BigDecimal(usdt).movePointRight(6).toBigIntegerExact());
    }

    static void p(String s) {
        System.out.println("PROBE|" + s);
    }

    @Test
    void runScenario() {
        Instant t0 = Instant.now().minus(Duration.ofHours(3)).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        Instant m = t0;
        Address mixer0 = w("MIX0"), src = w("SRC"), hub = w("HUB"), c1 = w("CON1"), c2 = w("CON2"), exch = w("EXCH"),
                mixer = w("MIX1");
        List<Address> spokes = new ArrayList<>();
        for (int i = 1; i <= 20; i++)
            spokes.add(w("W" + (char) ('A' + i)));
        List<AddressLabel> labels = List.of(
                new AddressLabel(mixer0, LabelCategory.MIXER, "Synthetic mixer 0", "synthetic-scenario", 0.9,
                        t0.minusSeconds(86400), Signal.EvidenceLevel.RISK_SIGNAL, null),
                new AddressLabel(mixer, LabelCategory.MIXER, "Synthetic mixer 1", "synthetic-scenario", 0.9,
                        t0.minusSeconds(86400), Signal.EvidenceLevel.RISK_SIGNAL, null),
                new AddressLabel(exch, LabelCategory.EXCHANGE, "Synthetic exchange", "synthetic-scenario", 0.95,
                        t0.minusSeconds(86400), Signal.EvidenceLevel.CONFIRMED_BY_SOURCE, null));

        List<ValueFlow> flows = new ArrayList<>();
        flows.add(f(mixer0, src, "120000", m)); // 1. mixer-funded source
        flows.add(f(src, hub, "100000", m.plusSeconds(120))); // 2. hub receives 100k
        for (int i = 0; i < 20; i++)
            flows.add(f(hub, spokes.get(i), "5000", m.plusSeconds(300 + i))); // 3. dispersal to 20
        for (int i = 0; i < 10; i++)
            flows.add(f(spokes.get(i), c1, "4990", m.plusSeconds(600 + 30L * i))); // 4. consolidation 1
        flows.add(f(c1, exch, "20000", m.plusSeconds(1500))); // 5. to a known exchange
        flows.add(f(c1, mixer, "29900", m.plusSeconds(1560))); // and to a mixer
        for (int i = 10; i < 20; i++)
            flows.add(f(spokes.get(i), c2, "4980", m.plusSeconds(1800 + 30L * (i - 10)))); // 6. consolidation 2
        flows.add(f(c2, hub, "49000", m.plusSeconds(2400))); // 7. funds come back to the hub (circular)
        Address d1 = w("D1"), d2 = w("D2"), d3 = w("D3");
        flows.add(f(hub, d1, "9500", m.plusSeconds(2700))); // 8. structuring just below 10k
        flows.add(f(hub, d2, "9600", m.plusSeconds(3000)));
        flows.add(f(hub, d3, "9700", m.plusSeconds(3300)));
        Address p1 = w("P1"), p2 = w("P2"), p3 = w("P3"), p4 = w("P4");
        flows.add(f(hub, p1, "20000", m.plusSeconds(3600))); // 9. peel chain
        flows.add(f(p1, p2, "18000", m.plusSeconds(3720)));
        flows.add(f(p1, exch, "2000", m.plusSeconds(3730)));
        flows.add(f(p2, p3, "16000", m.plusSeconds(3840)));
        flows.add(f(p2, exch, "2000", m.plusSeconds(3850)));
        flows.add(f(p3, p4, "14000", m.plusSeconds(3960)));
        flows.add(f(p3, exch, "2000", m.plusSeconds(3970)));

        // ---- A. detection, profiling and scoring: the production pipeline with
        // default configuration
        IntelligencePipeline pipe = IntelligencePipeline.inMemory(DetectionConfig.defaults(), ScoringConfig.defaults(),
                Clock.fixed(m.plusSeconds(4000), ZoneOffset.UTC));
        labels.forEach(pipe.labels()::save);
        List<Signal> all = new ArrayList<>();
        Map<String, String> errors = new TreeMap<>();
        for (ValueFlow fl : flows) {
            var r = pipe.onFlow(fl);
            all.addAll(r.newSignals());
            errors.putAll(r.detectorErrors());
        }
        Map<String, String> names = new TreeMap<>();
        names.put(mixer0.value(), "MIX0");
        names.put(src.value(), "SRC");
        names.put(hub.value(), "HUB");
        names.put(c1.value(), "CON1");
        names.put(c2.value(), "CON2");
        names.put(exch.value(), "EXCH");
        names.put(mixer.value(), "MIX1");
        for (int i = 0; i < 20; i++)
            names.put(spokes.get(i).value(), "W" + (i + 1));
        names.put(d1.value(), "D1");
        names.put(d2.value(), "D2");
        names.put(d3.value(), "D3");
        names.put(p1.value(), "P1");
        names.put(p2.value(), "P2");
        names.put(p3.value(), "P3");
        names.put(p4.value(), "P4");
        p("flows=" + flows.size() + " signals=" + all.size() + " detectorErrors=" + errors);
        Map<String, List<String>> bySubject = new TreeMap<>();
        for (Signal s : all)
            bySubject
                    .computeIfAbsent(names.getOrDefault(s.address().value(), s.address().value()),
                            k -> new ArrayList<>())
                    .add(s.type() + "/" + s.severity() + "/"
                            + String.format(java.util.Locale.ROOT, "%.2f", s.confidence()));
        bySubject.forEach((k, v) -> p("signal " + k + " " + v));
        for (Address a : List.of(src, hub, c1, c2, spokes.get(0), spokes.get(15), d1, p1, p4)) {
            var sc = pipe.scoring().latest(a);
            p("score " + names.get(a.value()) + " " + sc.map(r -> r.score() + " " + r.level()).orElse("none"));
        }

        // ---- B. reconstruction: the investigation service of the application (graph,
        // exposure, wallet)
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(OciApplication.class,
                ApiTestSupport.TestBeans.class).profiles("test")
                .run("--server.port=0", "--oci.demo.networks=tron");
        try {
            LabelCatalog catalog = ctx.getBean(LabelCatalog.class);
            labels.forEach(catalog::save);
            ctx.getBean(ChainIngestionService.class).restoreIntelligence(flows, List.of(), List.of());
            InvestigationService inv = ctx.getBean(InvestigationService.class);
            var g = inv.graph(hub, 3, null, null, null, 500);
            p("graph root=HUB depth=3 nodes=" + g.nodes().size() + " edges=" + g.edges().size() + " truncated="
                    + g.truncated());
            p("graph nodes " + g.nodes().stream()
                    .map(n -> names.getOrDefault(n.address(), n.address()) + "@" + n.depth()).sorted().toList());
            var g80 = inv.graph(hub, 3, null, null, null, 80);
            p("graph default UI limit (80) nodes=" + g80.nodes().size() + " truncated=" + g80.truncated());
            for (Address a : List.of(hub, c1, p4, spokes.get(0))) {
                var e = inv.exposure(a, 3);
                p("exposure " + names.get(a.value()) + " direct="
                        + e.direct().stream()
                                .map(x -> x.category() + ":" + x.hops() + ":"
                                        + String.format(java.util.Locale.ROOT, "%.3f", x.share()))
                                .toList()
                        + " indirect=" + e.indirect().stream().map(x -> x.category() + ":" + x.hops() + ":"
                                + String.format(java.util.Locale.ROOT, "%.3f", x.share())).toList());
            }
            var wa = inv.wallet(hub);
            p("wallet HUB txCount=" + wa.txCount() + " counterparties=" + wa.counterparties().size());
        } finally {
            ctx.close();
        }
    }
}
