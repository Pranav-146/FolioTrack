package com.foliotrack.dto;

import java.time.Instant;
import java.util.List;

// The window actually used (defaults filled in), so a client can see what it got and ask for the next one.
// truncated: more snapshots fell in [from, to) than the limit; points then holds the most recent ones.
public record PortfolioHistoryResponse(
        Instant from,
        Instant to,
        boolean truncated,
        // Oldest first, ready to plot
        List<SnapshotPoint> points) {
}
