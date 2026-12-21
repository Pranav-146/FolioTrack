// Timestamps from the API are ISO-8601 instants (UTC). They are shown in the viewer's own time zone.
const dateTime = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' })
const dateOnly = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium' })
const timeOnly = new Intl.DateTimeFormat(undefined, { timeStyle: 'short' })

export function formatDateTime(iso) {
  return iso ? dateTime.format(new Date(iso)) : '—'
}

export function formatDate(iso) {
  return iso ? dateOnly.format(new Date(iso)) : '—'
}

export function formatTime(iso) {
  return iso ? timeOnly.format(new Date(iso)) : '—'
}
