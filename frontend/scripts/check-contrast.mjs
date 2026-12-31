// Text has to be readable, and edges that say something visible, on everything
// they're put on. Reads the colours from the stylesheet itself.

import { readFileSync } from 'node:fs'

const css = readFileSync(new URL('../src/index.css', import.meta.url), 'utf8')
const colour = (name) => css.match(new RegExp(`--color-${name}: #([0-9a-f]{6})`))[1]

function light(hex) {
  const [r, g, b] = [0, 2, 4]
    .map((i) => parseInt(hex.slice(i, i + 2), 16) / 255)
    .map((v) => (v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

let failures = 0
for (const [least, names] of [[4.5, ['ink', 'ink-2', 'ink-3', 'danger']], [3, ['edge-strong']]]) {
  for (const name of names) {
    for (const surface of ['base', 'surface', 'raised']) {
      const [a, b] = [light(colour(name)), light(colour(surface))]
      const contrast = (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05)
      if (contrast < least) {
        console.error(`FAIL ${name} on ${surface}: ${contrast.toFixed(2)}, needs ${least}`)
        failures += 1
      }
    }
  }
}
if (failures) process.exit(1)
console.log('contrast ok')
