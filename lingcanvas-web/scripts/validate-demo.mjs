import { createHash } from 'node:crypto'
import { readdir, readFile } from 'node:fs/promises'
import { parseEntry, parseManifest } from '../src/demo/schema.ts'

const base = new URL('../public/demo/v1/', import.meta.url)
const manifest = parseManifest(JSON.parse(await readFile(new URL('manifest.json', base), 'utf8')))
const required = {
  cases: ['batch-partial', 'trade-once', 'unknown-receipt', 'batch-fairness'],
  comparisons: ['fair-vs-fifo', 'aimd-vs-fixed'],
  reports: ['single-host']
}
const tracked = ['manifest.json']
for (const kind of Object.keys(required)) {
  if (!required[kind].every(id => manifest[kind].some(entry => entry.id === id))) {
    throw new Error(`Required demo files missing from ${kind}`)
  }
  for (const entry of manifest[kind]) {
    const file = await readFile(new URL(entry.path, base))
    if (createHash('sha256').update(file).digest('hex') !== entry.sha256) {
      throw new Error(`Demo SHA-256 mismatch for ${entry.path}`)
    }
    try {
      parseEntry(manifest, kind, entry, JSON.parse(file.toString('utf8')))
    } catch (error) {
      throw new Error(`Invalid demo file ${entry.path}`, { cause: error })
    }
    tracked.push(entry.path)
  }
}

const children = await readdir(base, { withFileTypes: true })
const files = []
for (const child of children) {
  if (child.isFile()) files.push(child.name)
  else if (child.isDirectory() && Object.hasOwn(required, child.name)) {
    const entries = await readdir(new URL(`${child.name}/`, base), { withFileTypes: true })
    if (entries.some(entry => !entry.isFile())) throw new Error('Unexpected demo directory entry')
    files.push(...entries.map(entry => `${child.name}/${entry.name}`))
  } else throw new Error(`Unexpected demo path ${child.name}`)
}
if (JSON.stringify(files.sort()) !== JSON.stringify(tracked.sort())) {
  throw new Error('Public demo directory contains unlisted files')
}
console.log(`Verified ${tracked.length - 1} public demo files`)
