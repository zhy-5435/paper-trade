package com.stocksim.match.engine;

import java.util.List;

public record JournalAckCmd(int sourceStripe, List<JournalAckLeg> legs, long maxSeq, String traceId)
        implements MatchCommand {

    @Override
    public String stockCode() {
        return null;
    }

    public record JournalAckLeg(String orderNo, String stockCode, long qty) {
    }
}
