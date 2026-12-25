import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { fetchApplications, fetchCampaignsPage, fetchPackages } from '@/api/catalog'
import { listTemplates } from '@/api/templates'
import type { CreationTemplate } from '@/types/templates'
import type {
  ApiCampaign,
  ApplicationViewModel,
  CampaignCursor,
  CampaignViewModel,
  CreditPackageViewModel
} from '@/types/api'
import {
  compareCampaignOrder,
  eligibleCampaignsForPackage,
  enrichApplication,
  enrichCampaign,
  enrichPackage
} from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'

export const useCatalogStore = defineStore('catalog', () => {
  const applications = ref<ApplicationViewModel[]>([])
  const templates = ref<CreationTemplate[]>([])
  const templatesLoading = ref(false)
  const templatesError = ref('')
  const packages = ref<CreditPackageViewModel[]>([])
  const rawCampaigns = ref<ApiCampaign[]>([])
  const nextCampaignCursor = ref<CampaignCursor | null>(null)

  const appsLoading = ref(false)
  const appsError = ref('')
  const packagesLoading = ref(false)
  const packagesError = ref('')
  const campaignsLoading = ref(false)
  const campaignsLoadingMore = ref(false)
  const campaignsError = ref('')
  const clockMs = ref(Date.now())

  const tools = computed(() => applications.value.length ? applications.value : [
    enrichApplication({ appId: '101', title: '灵感插画', description: '从一句描述开始创作插画', modelIds: ['301'], cover: '/samples/styles/watercolor.webp' }),
    enrichApplication({ appId: '102', title: '商品场景', description: '为商品构思不同展示场景', modelIds: ['301'], cover: '/samples/styles/daylight.webp' }),
    enrichApplication({ appId: '103', title: '人像写真', description: '定格自然光线与胶片神态', modelIds: ['301'], cover: '/samples/styles/breeze.webp' }),
    enrichApplication({ appId: '104', title: '风景壁纸', description: '构建辽阔山海与治愈光影', modelIds: ['301'], cover: '/samples/styles/sunny.webp' }),
    enrichApplication({ appId: '105', title: '室内设计', description: '探索空间布局、材质与陈设氛围', modelIds: ['301'], cover: '/samples/styles/nordic.webp' }),
    enrichApplication({ appId: '106', title: '萌宠创作', description: '捕捉毛孩子的可爱神态与奇趣造型', modelIds: ['301'], cover: '/samples/styles/clay.webp' }),
    enrichApplication({ appId: '107', title: '国风艺术', description: '融合水墨留白、青绿山水与东方意境', modelIds: ['301'], cover: '/samples/styles/mineral.webp' }),
    enrichApplication({ appId: '108', title: '创意海报', description: '打造高识别度视觉主图与立体海报', modelIds: ['301'], cover: '/samples/styles/gloss.webp' })
  ])

  const packagesById = computed<Record<string, CreditPackageViewModel>>(() => {
    const map: Record<string, CreditPackageViewModel> = {}
    for (const pkg of packages.value) {
      map[pkg.packageId] = pkg
    }
    return map
  })

  const visibleCampaigns = computed<CampaignViewModel[]>(() => {
    const now = clockMs.value
    const list: CampaignViewModel[] = []
    for (const camp of rawCampaigns.value) {
      const enriched = enrichCampaign(camp, packagesById.value, now)
      if (enriched) list.push(enriched)
    }
    return list.sort(compareCampaignOrder)
  })

  const activeCampaignCount = computed(
    () => visibleCampaigns.value.filter((c) => c.phase === 'ACTIVE').length
  )

  function eligibleCampaignsFor(packageId: string): CampaignViewModel[] {
    return eligibleCampaignsForPackage(
      visibleCampaigns.value,
      packagesById.value[packageId],
      !campaignsError.value
    )
  }

  const featuredCampaign = computed<CampaignViewModel | null>(() => {
    if (campaignsError.value) return null
    const matched = visibleCampaigns.value.filter((c) =>
      eligibleCampaignsFor(c.packageId).some((item) => item.campaignId === c.campaignId)
    )
    if (matched.length > 0) return matched[0]
    return visibleCampaigns.value.find((c) => c.phase === 'ACTIVE' && c.admissionAvailable !== false && c.available > 0) ?? null
  })

  function refreshClock(): void {
    clockMs.value = Date.now()
  }

  function pauseCampaign(campaignId: string): void {
    rawCampaigns.value = rawCampaigns.value.map(campaign => campaign.campaignId === campaignId
      ? { ...campaign, admissionAvailable: false } : campaign)
  }

  // Share the in-flight promise so callers awaiting a price refresh see the same result.
  function shared<T extends unknown[]>(request: (...params: T) => Promise<void>) {
    let inFlight: Promise<void> | undefined
    return (...params: T) => inFlight ??= request(...params).finally(() => { inFlight = undefined })
  }

  const loadApplications = shared(async function loadApps(): Promise<void> {
    appsLoading.value = true
    appsError.value = ''
    try {
      const data = await fetchApplications()
      applications.value = data.map(enrichApplication)
    } catch (err) {
      appsError.value = formatApiErrorMessage(err, '应用目录加载失败，请稍后重试。')
    } finally {
      appsLoading.value = false
    }
  })

  const loadPackages = shared(async function loadOffers(): Promise<void> {
    packagesLoading.value = true
    packagesError.value = ''
    try {
      const data = await fetchPackages()
      packages.value = data.map((pkg, idx) => enrichPackage(pkg, idx))
    } catch (err) {
      packagesError.value = formatApiErrorMessage(err, '套餐目录加载失败，请稍后重试。')
    } finally {
      packagesLoading.value = false
    }
  })

  const loadCampaigns = shared(async function loadFirstPage(limit: number = 100): Promise<void> {
    if (campaignsLoadingMore.value) return
    campaignsLoading.value = true
    campaignsError.value = ''
    try {
      const page = await fetchCampaignsPage({ limit })
      rawCampaigns.value = page.items
      nextCampaignCursor.value = page.nextCursor
      refreshClock()
    } catch (err) {
      campaignsError.value = formatApiErrorMessage(err, '限时活动加载失败，请稍后重试。')
    } finally {
      campaignsLoading.value = false
    }
  })

  async function loadMoreCampaigns(limit = 100): Promise<void> {
    if (!nextCampaignCursor.value || campaignsLoadingMore.value || campaignsLoading.value) return
    campaignsLoadingMore.value = true
    try {
      const page = await fetchCampaignsPage({ limit, cursor: nextCampaignCursor.value })
      const seen = new Set(rawCampaigns.value.map((c) => c.campaignId))
      for (const item of page.items) {
        if (!seen.has(item.campaignId)) {
          rawCampaigns.value.push(item)
        }
      }
      nextCampaignCursor.value = page.nextCursor
      refreshClock()
    } catch (err) {
      campaignsError.value = formatApiErrorMessage(err, '加载更多活动失败，请稍后重试。')
    } finally {
      campaignsLoadingMore.value = false
    }
  }

  const loadTemplates = shared(async function loadTemplateCatalog(): Promise<void> {
    templatesLoading.value = true
    templatesError.value = ''
    const controller = new AbortController()
    try {
      const data = await listTemplates(controller.signal)
      templates.value = data.items
    } catch (err) {
      templatesError.value = formatApiErrorMessage(err, '模板目录加载失败，请稍后重试。')
    } finally {
      templatesLoading.value = false
    }
  })

  async function loadAllPublicCatalog(): Promise<void> {
    await Promise.all([loadApplications(), loadPackages(), loadCampaigns()])
  }

  return {
    applications,
    templates,
    templatesLoading,
    templatesError,
    tools,
    clockMs,
    packages,
    packagesById,
    rawCampaigns,
    visibleCampaigns,
    activeCampaignCount,
    featuredCampaign,
    eligibleCampaignsFor,
    nextCampaignCursor,
    appsLoading,
    appsError,
    packagesLoading,
    packagesError,
    campaignsLoading,
    campaignsLoadingMore,
    campaignsError,
    pauseCampaign,
    refreshClock,
    loadApplications,
    loadTemplates,
    loadPackages,
    loadCampaigns,
    loadMoreCampaigns,
    loadAllPublicCatalog
  }
})
