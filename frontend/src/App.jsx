import { useCallback, useEffect, useRef, useState } from 'react'
import { checkHealth, downloadUrl, prepareDownload, resolveMedia } from './api.js'
import { Acknowledgement, hasAcknowledged } from './components/Acknowledgement.jsx'
import { MediaCard } from './components/MediaCard.jsx'
import { Notice, StatusChip } from './components/Primitives.jsx'
import { UrlForm } from './components/UrlForm.jsx'
import { findLink } from './links.js'

// Render's free tier sleeps after ~15 minutes, so the first request can take
// most of a minute. Say so rather than looking broken.
const COLD_START_HINT_MS = 6000

// How long until the status is asked for again, doubling up to a minute.
const FIRST_RETRY_MS = 3000

export default function App() {
  const [acknowledged, setAcknowledged] = useState(hasAcknowledged)
  const [url, setUrl] = useState('')
  const [media, setMedia] = useState(null)
  const [error, setError] = useState(null)
  const [busy, setBusy] = useState(false)
  const [slow, setSlow] = useState(false)
  const [startedId, setStartedId] = useState(null)
  const [lowered, setLowered] = useState(null)
  const [health, setHealth] = useState(null)

  const abortRef = useRef(null)
  const timersRef = useRef([])

  const clearTimers = useCallback(() => {
    timersRef.current.forEach(clearTimeout)
    timersRef.current = []
  }, [])

  useEffect(() => {
    // Mirrors the app's READY / LIMITED chip: without ffmpeg the server can't
    // combine separate video and audio, which caps quality.
    const controller = new AbortController()
    let timer
    const ask = async (wait) => {
      try {
        setHealth(await checkHealth(controller.signal))
      } catch {
        if (controller.signal.aborted) return
        timer = setTimeout(() => ask(Math.min(wait * 2, 60_000)), wait)
      }
    }
    ask(FIRST_RETRY_MS)
    return () => {
      controller.abort()
      clearTimeout(timer)
    }
  }, [])

  useEffect(
    () => () => {
      abortRef.current?.abort()
      clearTimers()
    },
    [clearTimers],
  )

  const fetchMedia = useCallback(async () => {
    abortRef.current?.abort()
    clearTimers()

    const controller = new AbortController()
    abortRef.current = controller

    setBusy(true)
    setSlow(false)
    setError(null)
    setMedia(null)
    setStartedId(null)
    setLowered(null)

    timersRef.current.push(setTimeout(() => setSlow(true), COLD_START_HINT_MS))

    // Kept with the result: by the time a quality is picked, the text box may
    // hold another link.
    const source = findLink(url)
    try {
      const result = await resolveMedia(source, controller.signal)
      setMedia({ ...result, source })
    } catch (err) {
      if (err.name === 'AbortError') return
      setError({ message: err.message, detail: err.detail })
    } finally {
      if (abortRef.current === controller) {
        setBusy(false)
        setSlow(false)
        clearTimers()
      }
    }
  }, [url, clearTimers])

  const cancel = useCallback(() => {
    abortRef.current?.abort()
    abortRef.current = null
    clearTimers()
    setBusy(false)
    setSlow(false)
  }, [clearTimers])

  const startDownload = useCallback(
    async (format) => {
      // Shares the fetch's controller: a new link, or another quality, ends this.
      abortRef.current?.abort()
      clearTimers()
      const controller = new AbortController()
      abortRef.current = controller

      setStartedId(format.id)
      setError(null)
      setLowered(null)
      let ready
      try {
        ready = await prepareDownload(media.source, format.id, controller.signal)
      } catch (err) {
        if (err.name === 'AbortError') return
        setError({ message: err.message, detail: err.detail })
        setStartedId(null)
        return
      }
      if (ready.lowered) setLowered(ready.label)

      // A real anchor click hands the response to the browser's own download
      // manager, so the file never passes through JS memory. In this tab, as a new
      // one would be blocked this long after the tap; the page stays where it is.
      const anchor = document.createElement('a')
      anchor.href = downloadUrl(media.source, ready.formatId)
      anchor.download = ''
      document.body.appendChild(anchor)
      anchor.click()
      anchor.remove()
      timersRef.current.push(setTimeout(() => setStartedId(null), 8000))
    },
    [media, clearTimers],
  )

  if (!acknowledged) {
    return <Acknowledgement onAccept={() => setAcknowledged(true)} />
  }

  const status = !health
    ? { label: 'Connecting', tone: 'neutral' }
    : health.ffmpeg
      ? { label: 'Ready', tone: 'success' }
      : { label: 'Limited', tone: 'warning' }

  return (
    <main className="mx-auto w-full max-w-md px-5 pb-14">
      <header className="flex items-center gap-3 py-4">
        <img src="/icon.png" alt="" width="34" height="34" className="rounded-[10px]" />
        <span className="text-[19px] font-extrabold tracking-[-0.3px]">AnyDown</span>
        <span className="flex-1" />
        <StatusChip label={status.label} tone={status.tone} />
      </header>

      <div className="mt-5">
        <UrlForm
          url={url}
          onUrlChange={setUrl}
          onSubmit={fetchMedia}
          onCancel={cancel}
          busy={busy}
        />
      </div>

      <div className="mt-4 space-y-4">
        {health && !health.ffmpeg && (
          <Notice tone="warning">
            ffmpeg isn&apos;t available on the server, so video and audio can&apos;t be
            combined. Quality is capped and some sites won&apos;t work at all.
          </Notice>
        )}

        {slow && (
          <Notice>
            Still waiting — the server sleeps when idle and can take up to a minute
            to wake up.
          </Notice>
        )}

        {error && (
          <Notice tone="error" detail={error.detail} onDismiss={() => setError(null)}>
            {error.message}
          </Notice>
        )}

        {lowered && (
          <Notice onDismiss={() => setLowered(null)}>
            That quality is over the server&apos;s size limit, so you&apos;re getting{' '}
            {lowered} instead.
          </Notice>
        )}

        {/* Said out loud by screen readers; what's found appears without a sound. */}
        <p role="status" className="sr-only">
          {busy ? 'Reading link' : media ? `Found ${media.title || 'a video'}` : ''}
          {startedId ? ' Starting download' : ''}
        </p>

        {media && (
          <div className="pt-6">
            <MediaCard media={media} onDownload={startDownload} startedId={startedId} />
          </div>
        )}
      </div>
    </main>
  )
}
