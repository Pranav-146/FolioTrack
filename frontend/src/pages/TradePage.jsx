import OrderForm from '../components/OrderForm.jsx'
import PageHeading from '../components/PageHeading.jsx'

export default function TradePage() {
  return (
    <>
      <PageHeading>Trade</PageHeading>
      <OrderForm onFilled={() => {}} />
    </>
  )
}
