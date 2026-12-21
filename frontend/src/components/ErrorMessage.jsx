// An API or validation error, announced to screen readers (role="alert")
export default function ErrorMessage({ error, title }) {
  if (!error) return null
  return (
    <div role="alert" className="mt-4 rounded-md border border-red-300 bg-red-50 p-3 text-sm text-red-900">
      <p>
        <strong className="font-semibold">{title ?? (error.status ? `Error ${error.status}: ` : 'Error: ')}</strong>
        {error.message}
      </p>
      {error.fieldErrors?.length > 0 && (
        <ul className="mt-2 list-disc pl-5">
          {error.fieldErrors.map((fe) => (
            <li key={fe.field}>
              {fe.field}: {fe.message}
            </li>
          ))}
        </ul>
      )}
    </div>
  )
}
