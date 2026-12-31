import { defineConfig, loadEnv } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

/**
 * What the built page may load, and from where. In the page itself and not in
 * netlify.toml, as only the build knows the server's address.
 */
function contentPolicy(apiBase) {
  const api = /^https?:/i.test(apiBase) ? new URL(apiBase).origin : ''
  const policy = [
    "default-src 'none'",
    "script-src 'self'",
    "style-src 'self'",
    "font-src 'self'",
    // Thumbnails come from whichever site the link is for.
    "img-src 'self' https: data:",
    `connect-src 'self' ${api}`.trim(),
    "base-uri 'none'",
    "form-action 'none'",
  ].join('; ')
  return {
    name: 'content-policy',
    // The dev server needs scripts inside the page, which this forbids.
    apply: 'build',
    transformIndexHtml: () => [
      {
        tag: 'meta',
        attrs: { 'http-equiv': 'Content-Security-Policy', content: policy },
        injectTo: 'head-prepend',
      },
    ],
  }
}

export default defineConfig(({ mode }) => ({
  plugins: [
    react(),
    tailwindcss(),
    contentPolicy(loadEnv(mode, process.cwd(), 'VITE_').VITE_API_BASE || ''),
  ],
  build: {
    target: 'es2020',
    sourcemap: false,
  },
}))
