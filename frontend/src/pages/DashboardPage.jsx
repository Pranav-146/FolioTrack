import PageHeading from '../components/PageHeading.jsx'
import PortfolioTable from '../components/PortfolioTable.jsx'

export default function DashboardPage() {
  return (
    <>
      <PageHeading>Dashboard</PageHeading>
      <PortfolioTable refreshKey={0} />
    </>
  )
}
