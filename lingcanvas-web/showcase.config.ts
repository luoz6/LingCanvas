// Standalone, read-only development server. Never loads the BFF or gateway proxy.
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

function seed(name: string) {
  return readFileSync(new URL('../sql/ai/' + name, import.meta.url), 'utf8')
}
const catalog = seed('06-local-catalog.sql')
const packages = Array.from(catalog.matchAll(/\((20[123]),(\d+),(\d+),'ACTIVE'\)/g),
  ([, packageId, price, credits]) => ({ packageId, priceFen: Number(price), credits: Number(credits), version: 1 }))
const applications = Array.from(catalog.matchAll(/\((10[12]),'([^']+)','([^']+)','ACTIVE'\)/g),
  ([, appId, title, description]) => ({ appId, title, description, modelIds: ['301'], cover: null }))
const templates = Array.from(seed('27-style-templates.sql').matchAll(
  /\((\d+),(\d+),(\d+),'([^']+)',\s*'([^']+)',\s*'[^']+',\s*'([^']+)',\s*'([^']+)','([^']+)'/g),
  ([, templateId, version, appId, title, schema, styles, modelIds, cover]) => ({
    templateId, appId, title, version: Number(version), ...JSON.parse(schema), styles: JSON.parse(styles), modelIds: JSON.parse(modelIds), cover
  }))
if (packages.length !== 3 || applications.length !== 2 || templates.length !== 8) throw new Error('Check local catalog fixtures')

const base = Date.now()
const hours = (h: number) => new Date(base + h * 3600000).toISOString()
const campaigns = packages.map(({ packageId, credits }, i) => ({
  packageId, credits, campaignId: String(901 + i), packageVersion: 1, priceFen: [590,1990,4990][i],
  available: [38,50,0][i], startAt: hours([-1,3,-2][i]), endAt: hours([3,27,2][i])
}))
const pages = new Map<string, unknown>([
  ['/api/applications', applications], ['/api/packages', packages], ['/api/campaigns', campaigns],
  ['/api/templates', { items: templates, demoUnitCredits: 10, demoBatchLimit: 6 }], ['/api/community/posts', { items: [] }], ['/api/community/references', []]
])

export default defineConfig({
  envDir: false,
  resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) } },
  plugins: [vue(), {
    name: 'local-catalog-only',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const path = req.url?.split('?')[0] ?? ''
        if (!/^\/(api|bff|lingcanvas)\//.test(path)) return next()
        const result = req.method === 'GET' ? pages.get(path) : undefined
        res.writeHead(result ? 200 : 403, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
        res.end(JSON.stringify(result ?? { code:'READ_ONLY', message:'示例模式仅支持浏览。' }))
      })
    }
  }]
})
