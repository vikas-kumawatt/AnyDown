// The same rules as android/.../domain/Links.kt.

// What a sentence puts after a link: `(see https://x.y/z).`
const TRAILING = '.,;:!?\'"»”’>)]}'

const count = (text, char) => text.split(char).length - 1

/** The first link in pasted text, which is rarely just a link, or the text itself. */
export function findLink(text) {
  const found = text.match(/https?:\/\/\S+/i)?.[0]
  if (!found) return text.trim()
  // Lists arrive comma-separated without spaces often enough to matter.
  let url = found.split(/,(?=https?:\/\/)/i)[0]
  while (TRAILING.includes(url.at(-1))) {
    // Keep a bracket the link itself opened: /wiki/Foo_(bar)
    if (url.endsWith(')') && count(url, '(') >= count(url, ')')) break
    url = url.slice(0, -1)
  }
  return url
}
