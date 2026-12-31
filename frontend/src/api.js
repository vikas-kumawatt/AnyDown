const API_BASE = (import.meta.env.VITE_API_BASE || '').replace(/\/+$/, '')
const APP_KEY = import.meta.env.VITE_APP_KEY || ''

// Messages the UI shows for each backend error code. Anything unrecognised
// falls back to the server's own message.
const FRIENDLY = {
  UNSUPPORTED_URL: "That link can't be used — check it's a public http(s) address.",
  NEEDS_FFMPEG:
    'This link only offers separate video and audio tracks, which the server ' +
    "needs ffmpeg to combine — and ffmpeg isn't available.",
  PRIVATE_CONTENT:
    'That content is private or login-walled. Only public content works.',
  RATE_LIMITED: 'Too many requests. Wait a minute and try again.',
  NO_FORMATS: 'Nothing downloadable was found at that link.',
  BUSY: 'The server is busy. Try again in a moment.',
  UPSTREAM_ERROR: 'The platform refused the request. Fetch the link again.',
}

export class ApiError extends Error {
  constructor(code, message, detail) {
    super(message)
    this.code = code
    // The server's own words, shown behind "Show details". A polished lie is
    // worse than the raw line when a platform breaks.
    this.detail = detail
  }
}

export async function resolveMedia(url, signal) {
  const media = await post('/api/resolve', { url }, signal)
  if (!Array.isArray(media.formats)) throw new ApiError('BAD_REPLY', BAD_REPLY)
  const formats = media.formats.filter((format) => format?.id && format.label)
  if (!formats.length) throw new ApiError('NO_FORMATS', FRIENDLY.NO_FORMATS)
  return { ...media, formats }
}

// How a download would go, asked before starting it: once the browser has it, its
// errors are out of this page's sight. Answers with the choice to download, which
// is another one if this is over the server's size limit.
export async function prepareDownload(url, formatId, signal) {
  try {
    const ready = await post('/api/prepare', { url, formatId }, signal)
    if (!ready.formatId) throw new ApiError('BAD_REPLY', BAD_REPLY)
    return ready
  } catch (error) {
    // A server from before this call existed: download without asking.
    if (error.code === 'NO_SUCH_CALL') return { formatId, lowered: false }
    throw error
  }
}

// Longer than the slowest answer there is: a minute to wake up, and then the work.
const PATIENCE_MS = 90_000

const BAD_REPLY =
  "The server's answer made no sense. It may be restarting, so try again in a minute."

// `signal` is the person's own Cancel. Running out of patience is an error instead,
// or the page would go quiet without saying why.
async function post(path, payload, signal) {
  const gaveUp = new AbortController()
  const timer = setTimeout(() => gaveUp.abort(), PATIENCE_MS)
  const cancel = () => gaveUp.abort()
  signal?.addEventListener('abort', cancel)
  if (signal?.aborted) cancel()
  try {
    return await send(path, payload, gaveUp.signal)
  } catch (error) {
    if (error.name !== 'AbortError' || signal?.aborted) throw error
    throw new ApiError('TIMEOUT', "The server didn't answer. Try again in a minute.")
  } finally {
    clearTimeout(timer)
    signal?.removeEventListener('abort', cancel)
  }
}

async function send(path, payload, signal) {
  let response
  try {
    response = await fetch(`${API_BASE}${path}`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(APP_KEY ? { 'X-App-Key': APP_KEY } : {}),
      },
      body: JSON.stringify(payload),
      signal,
    })
  } catch (error) {
    if (error.name === 'AbortError') throw error
    throw new ApiError(
      'NETWORK',
      "Couldn't reach the server. If it was asleep, give it a minute and retry.",
    )
  }

  let body = null
  try {
    body = await response.json()
  } catch (error) {
    if (error.name === 'AbortError') throw error
    /* not JSON: said below */
  }

  if (!response.ok) {
    const missing = response.status === 404 && !body?.error
    const code = body?.error || (missing ? 'NO_SUCH_CALL' : 'EXTRACTION_FAILED')
    throw new ApiError(
      code,
      FRIENDLY[code] || body?.message || 'Something went wrong.',
      // The underlying error verbatim when the server has it (yt-dlp's own
      // words); otherwise the server's message, when it says more than the
      // friendly line does.
      body?.detail || (FRIENDLY[code] ? body?.message : undefined),
    )
  }
  // A web page where an answer should be: a proxy's own, or this site's.
  if (!body || typeof body !== 'object') throw new ApiError('BAD_REPLY', BAD_REPLY)
  return body
}

// A plain GET the browser can navigate to, so the file goes straight to the
// device's download manager. Fetching it into a Blob first would buffer the
// whole video in memory — the double-hop the PRD rules out.
export function downloadUrl(url, formatId) {
  const params = new URLSearchParams({ url, formatId })
  if (APP_KEY) params.set('k', APP_KEY)
  return `${API_BASE}/api/download?${params.toString()}`
}

export async function checkHealth(signal) {
  const response = await fetch(`${API_BASE}/api/health`, { signal })
  if (!response.ok) throw new ApiError('HEALTH', 'Backend is not healthy.')
  return response.json()
}
