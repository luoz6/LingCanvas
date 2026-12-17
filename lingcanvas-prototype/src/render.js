// Deterministic local demo. Persist only the numeric seed, never image bytes or prompts.
export function hash(text) {
  let seed = 1
  for (const c of text) seed = (Math.imul(seed, 31) + c.codePointAt(0)) >>> 0
  return seed
}
const urls = new Map()
export function png(seed) {
  if (urls.has(seed)) return urls.get(seed)
  let x = seed
  function rand() {
    x = (Math.imul(x, 1664525) + 1013904223) >>> 0
    return x / 4294967296
  }
  const canvas = document.createElement('canvas')
  canvas.width = canvas.height = 768
  const c = canvas.getContext('2d')
  const hue = seed % 360
  const sky = c.createLinearGradient(0, 0, 0, 520)
  sky.addColorStop(0, 'hsl(' + hue + ',60%,69%)')
  sky.addColorStop(1, '#ffe3bc')
  c.fillStyle = sky
  c.fillRect(0, 0, 768, 768)
  const sun = 180 + rand() * 408
  c.fillStyle = '#fff4d1'
  c.beginPath()
  c.arc(sun, 184 + rand() * 140, 76 + rand() * 70, 0, Math.PI * 2)
  c.fill()
  for (let i = 0; i < 7; i++) {
    c.fillStyle = 'hsl(' + ((hue + 20 + i * 4) % 360) + ',37%,' + (70 - 9 * i) + '%)'
    c.beginPath()
    c.moveTo(0, 768)
    const phase = rand() * 6
    for (let j = 0; j <= 768; j++) {
      const y =
        320 + i * 65 + Math.sin(phase + j / 135) * 83 + Math.sin(phase + j / 48) * 15 + rand() * 6
      c.lineTo(j, y)
    }
    c.lineTo(768, 768)
    c.fill()
  }
  for (let i = 0; i < 9; i++) {
    const a = rand() * 450 + 125,
      b = rand() * 146 + 64
    c.strokeStyle = '#302437'
    c.lineWidth = 2
    c.beginPath()
    c.moveTo(a - 10, b - 4)
    c.quadraticCurveTo(a, b, a, b + 6)
    c.quadraticCurveTo(a + 3, b - 1, a + 11, b - 3)
    c.stroke()
  }
  const img = c.getImageData(0, 0, 768, 768)
  for (let i = 0; i < img.data.length; i += 4) {
    const d = rand() * 14 - 7
    for (let j = 0; j < 3; j++) img.data[i + j] += d
  }
  c.putImageData(img, 0, 0)
  if (urls.size >= 12) urls.delete(urls.keys().next().value)
  urls.set(seed, canvas.toDataURL('image/png'))
  return urls.get(seed)
}
