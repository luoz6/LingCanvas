import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { fetchApplications, fetchCampaignsPage, fetchPackages } from '@/api/catalog'
import type {
  ApiCampaign,
  ApplicationViewModel,
  CampaignCursor,
  CampaignViewModel,
  CreditPackageViewModel
} from '@/types/api'
import { enrichApplication, enrichCampaign, enrichPackage } from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'

export const useCatalogStore = defineStore('catalog', () => {
  const applications = ref<ApplicationViewModel[]>([])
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
    return list
  })

  const activeCampaignCount = computed(
    () => visibleCampaigns.value.filter((c) => c.phase === 'ACTIVE').length
  )

  const featuredCampaign = computed<CampaignViewModel | null>(
    () => visibleCampaigns.value.find((c) => c.phase === 'ACTIVE' && c.available > 0) ?? null
  )

  function refreshClock(): void {
    clockMs.value = Date.now()
  }

  async function loadApplications(): Promise<void> {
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
  }

  async function loadPackages(): Promise<void> {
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
  }

  async function loadCampaigns(limit = 100): Promise<void> {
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
  }

  async function loadMoreCampaigns(limit = 100): Promise<void> {
    if (!nextCampaignCursor.value || campaignsLoadingMore.value) return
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

  async function loadAllPublicCatalog(): Promise<void> {
    await Promise.all([loadApplications(), loadPackages(), loadCampaigns()])
  }

  return {
    applications,
    packages,
    packagesById,
    rawCampaigns,
    visibleCampaigns,
    activeCampaignCount,
    featuredCampaign,
    nextCampaignCursor,
    appsLoading,
    appsError,
    packagesLoading,
    packagesError,
    campaignsLoading,
    campaignsLoadingMore,
    campaignsError,
    refreshClock,
    loadApplications,
    loadPackages,
    loadCampaigns,
    loadMoreCampaigns,
    loadAllPublicCatalog
  }
})
