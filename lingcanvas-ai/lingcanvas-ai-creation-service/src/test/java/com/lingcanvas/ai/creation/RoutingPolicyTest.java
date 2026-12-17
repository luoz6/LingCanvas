package com.lingcanvas.ai.creation;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RoutingPolicyTest {
    @Test
    void selectsTheSpecifiedFastEconomyAndAutoProviders() {
        var fast=new RoutingPolicy.Candidate(401,2,2000,8,0.1,25,1,1,"ELIGIBLE");
        var cheap=new RoutingPolicy.Candidate(403,1,6000,3,0.1,25,1,1,"ELIGIBLE");
        var excluded=new RoutingPolicy.Candidate(402,0,100,1,0,25,1,0,"NO_SLOT");
        var candidates=List.of(excluded,cheap,fast);
        assertEquals(fast,RoutingPolicy.FAST.choose(candidates));
        assertEquals(cheap,RoutingPolicy.ECONOMY.choose(candidates));
        assertEquals(fast,RoutingPolicy.AUTO.choose(candidates));
        assertEquals(cheap,RoutingPolicy.FIXED.choose(candidates));
        assertNull(RoutingPolicy.AUTO.choose(List.of(excluded)));
    }

    @Test
    void breaksEqualScoresByPriorityThenProviderAndHandlesZeroRanges() {
        var first=new RoutingPolicy.Candidate(401,1,2000,8,0.1,25,1,1,"ELIGIBLE");
        var later=new RoutingPolicy.Candidate(403,1,2000,8,0.1,25,1,1,"ELIGIBLE");
        var lowPriority=new RoutingPolicy.Candidate(400,2,2000,8,0.1,25,1,1,"ELIGIBLE");
        for (var policy:RoutingPolicy.values()) assertEquals(first,policy.choose(List.of(later,lowPriority,first)));
    }
}
