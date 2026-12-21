// Snapshot -> chart point. Exactly one point per real snapshot, in the server's order (oldest first): nothing is
// added, dropped, resampled or interpolated.
//  - time: the snapshot's real timestamp in ms, so the x axis spaces points by real time.
//  - y: totalValue as a number, ONLY to position the point in pixels (the one place money becomes a number; a
//    sub-cent float error is invisible at chart scale).
//  - totalValue / takenAt: the exact server strings, which is what the tooltip and the data table show.
export function toChartPoints(points) {
  return points.map((point) => ({
    time: Date.parse(point.takenAt),
    y: Number(point.totalValue),
    totalValue: point.totalValue,
    takenAt: point.takenAt,
  }))
}
