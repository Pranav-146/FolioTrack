// Always visible: FolioTrack is a paper-trading simulation, not a brokerage
export default function SimulatedNotice() {
  return (
    <p role="note" className="border-y border-amber-300 bg-amber-50 px-4 py-2 text-center text-sm text-amber-950">
      <strong className="font-semibold">Simulated paper trading. No real money.</strong> Prices are set by an
      administrator, not a market, and nothing here is investment advice.
    </p>
  )
}
