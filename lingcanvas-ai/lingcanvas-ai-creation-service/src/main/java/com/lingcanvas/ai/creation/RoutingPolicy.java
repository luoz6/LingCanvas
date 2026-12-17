package com.lingcanvas.ai.creation;

import java.util.Comparator;
import java.util.List;

enum RoutingPolicy {
    FIXED, FAST, ECONOMY, AUTO;

    record Candidate(long providerId,int priority,long etaMs,long estimatedMicros,double errorRate,
                     int sampleCount,int currentLimit,long availableSlots,String reason) {
        boolean eligible() { return "ELIGIBLE".equals(reason); }
    }

    Candidate choose(List<Candidate> candidates) {
        return rank(candidates).stream().findFirst().orElse(null);
    }

    List<Candidate> rank(List<Candidate> candidates) {
        var eligible=candidates.stream().filter(Candidate::eligible).toList();
        if (eligible.isEmpty()) return eligible;
        Comparator<Candidate> priority=Comparator.comparingInt(Candidate::priority).thenComparingLong(Candidate::providerId);
        var compare=switch (this) {
            case FIXED -> priority;
            case FAST -> Comparator.comparingLong(Candidate::etaMs).thenComparingLong(Candidate::estimatedMicros).thenComparing(priority);
            case ECONOMY -> Comparator.comparingLong(Candidate::estimatedMicros).thenComparingLong(Candidate::etaMs).thenComparing(priority);
            case AUTO -> auto(eligible).thenComparing(priority);
        };
        return eligible.stream().sorted(compare).toList();
    }

    private static Comparator<Candidate> auto(List<Candidate> eligible) {
        var time=eligible.stream().mapToLong(Candidate::etaMs).summaryStatistics();
        var cost=eligible.stream().mapToLong(Candidate::estimatedMicros).summaryStatistics();
        return Comparator.comparingDouble(c -> 0.45*scale(c.etaMs(),time.getMin(),time.getMax())
                +0.30*scale(c.estimatedMicros(),cost.getMin(),cost.getMax())+0.25*c.errorRate());
    }

    private static double scale(long value,long low,long high) {
        return high==low ? 0 : (double)(value-low)/(high-low);
    }
}
