import type {
  ApiApplication,
  ApiCampaign,
  ApiCreditLedgerEntry,
  ApiCreditPackage,
  ApiModelQuote,
  ApplicationViewModel,
  CampaignPhase,
  CampaignViewModel,
  CreditPackageViewModel,
  ModelQuoteViewModel
} from '@/types/api'

interface AppPresentationMeta {
  fallbackCoverUrl: string | null
  examplePrompt: string
  placeholderPrompt: string
  guidanceHint: string
}

const APP_META: Record<string, AppPresentationMeta> = {
  '101': {
    fallbackCoverUrl: '/samples/illustration-sample.jpg',
    placeholderPrompt: '描述画面主体、环境光线与插画质感，例如：山间的晨光穿过薄雾，近处有一座红色小屋。',
    examplePrompt: '山间的晨光穿过薄雾，近处有一座红色小屋，远处有松林与淡青色山脊，水彩插画质感。',
    guidanceHint: '建议包含主体、环境与画风三个要素。'
  },
  '102': {
    fallbackCoverUrl: '/samples/product-scene-sample.jpg',
    placeholderPrompt: '描述商品外观、摆放表面与光线方向，例如：白色陶瓷杯放在胡桃木桌面，窗边侧光，背景干净。',
    examplePrompt: '白色陶瓷杯放在胡桃木桌面，窗边自然侧光投下柔和阴影，浅米灰墙面背景干净克制。',
    guidanceHint: '建议明确商品材质、承托平面与光线方向。'
  }
}

const PACKAGE_META: Record<string, { title: string; subtitle: string; recommended?: boolean }> = {
  '201': {
    title: '轻享体验包',
    subtitle: '约可生成 10 张作品 · 轻量尝鲜',
    recommended: false
  },
  '202': {
    title: '创作进阶包',
    subtitle: '约可生成 35 张作品 · 推荐比稿',
    recommended: true
  },
  '203': {
    title: '工作室畅享包',
    subtitle: '约可生成 90 张作品 · 批量出图',
    recommended: false
  }
}

const MODEL_META: Record<string, { modelName: string; badgeText: string; maxPromptLength: number }> = {
  '301': {
    modelName: '灵绘 Banana 3 · 本地插画模型',
    badgeText: '服务正常',
    maxPromptLength: 2000
  },
  '302': {
    modelName: '万相 2.2 Flash',
    badgeText: '云端加速',
    maxPromptLength: 500
  }
}

export function enrichApplication(app: ApiApplication): ApplicationViewModel {
  const meta = APP_META[app.appId]
  return {
    ...app,
    description: app.description || '用一句画面描述，开始安静的图像创作。',
    coverUrl: app.cover || meta?.fallbackCoverUrl || null,
    examplePrompt:
      meta?.examplePrompt || '清晨的柔和侧光照在木质桌面与安静的室内角落，构图克制自然。',
    placeholderPrompt:
      meta?.placeholderPrompt || '描述你想看到的画面主体、光线氛围与构图细节。',
    guidanceHint: meta?.guidanceHint || '建议清晰交代主体、光线与整体氛围。'
  }
}

export function enrichPackage(pkg: ApiCreditPackage, index: number): CreditPackageViewModel {
  const meta = PACKAGE_META[pkg.packageId]
  return {
    ...pkg,
    title: meta?.title || `算力套餐 · ${pkg.credits} 点`,
    subtitle: meta?.subtitle || `一次性补充 ${pkg.credits} 点创作算力`,
    recommended: meta?.recommended ?? index === 0
  }
}

export function computeCampaignPhase(camp: ApiCampaign, nowMs: number): CampaignPhase | 'ENDED' {
  const startMs = new Date(camp.startAt).getTime()
  const endMs = new Date(camp.endAt).getTime()
  if (!Number.isFinite(startMs) || !Number.isFinite(endMs) || startMs >= endMs || nowMs >= endMs) return 'ENDED'
  if (nowMs < startMs) return 'UPCOMING'
  if (camp.available <= 0) return 'SOLD_OUT'
  return 'ACTIVE'
}

export function enrichCampaign(
  camp: ApiCampaign,
  packagesById: Record<string, CreditPackageViewModel>,
  nowMs: number
): CampaignViewModel | null {
  const phase = computeCampaignPhase(camp, nowMs)
  if (phase === 'ENDED') return null
  const pkg = packagesById[camp.packageId]
  const originalPriceFen = pkg && pkg.version === camp.packageVersion && pkg.credits === camp.credits &&
    pkg.priceFen > camp.priceFen ? pkg.priceFen : null
  const title = pkg
    ? `限时活动 · ${pkg.title}（${camp.credits} 点）`
    : `限时算力活动 · ${camp.credits} 点`
  return {
    ...camp,
    title,
    originalPriceFen,
    phase: camp.admissionAvailable === false ? 'PAUSED' : phase
  }
}

export function compareCampaignOrder(a: CampaignViewModel, b: CampaignViewModel): number {
  const rank = (phase: CampaignPhase) =>
    phase === 'ACTIVE' ? 0 : phase === 'UPCOMING' ? 1 : phase === 'PAUSED' ? 2 : 3
  const phaseDiff = rank(a.phase) - rank(b.phase)
  if (phaseDiff !== 0) return phaseDiff
  if (a.priceFen !== b.priceFen) return a.priceFen - b.priceFen
  const aEnd = Date.parse(a.endAt)
  const bEnd = Date.parse(b.endAt)
  if (Number.isFinite(aEnd) && Number.isFinite(bEnd) && aEnd !== bEnd) return aEnd - bEnd
  return a.campaignId.localeCompare(b.campaignId, undefined, { numeric: true })
}

export function isCampaignEligibleForPackage(
  camp: CampaignViewModel,
  pkg: CreditPackageViewModel | undefined,
  cacheValid = true
): boolean {
  if (!cacheValid || !pkg) return false
  return (
    camp.phase === 'ACTIVE' &&
    camp.packageId === pkg.packageId &&
    camp.packageVersion === pkg.version &&
    camp.credits === pkg.credits &&
    camp.admissionAvailable !== false &&
    camp.available > 0 &&
    camp.priceFen < pkg.priceFen
  )
}

export function eligibleCampaignsForPackage(
  campaigns: CampaignViewModel[],
  pkg: CreditPackageViewModel | undefined,
  cacheValid = true
): CampaignViewModel[] {
  if (!cacheValid || !pkg) return []
  return campaigns
    .filter((camp) => isCampaignEligibleForPackage(camp, pkg, cacheValid))
    .sort(compareCampaignOrder)
}

export function enrichModelQuote(quote: ApiModelQuote): ModelQuoteViewModel {
  const meta = MODEL_META[quote.modelId]
  return {
    ...quote,
    modelName: meta?.modelName || `创作模型 ${quote.modelId}`,
    badgeText: meta?.badgeText || '固定输出 · 768 × 768 PNG',
    maxPromptLength: meta?.maxPromptLength ?? 2000,
    width: 768,
    height: 768
  }
}

export function fallbackModelQuote(modelId: string): ModelQuoteViewModel {
  return enrichModelQuote({
    modelId,
    pricingVersion: 0,
    costCredits: 10
  })
}

export interface LedgerDisplay {
  label: string
  tone: 'success' | 'warning' | 'info' | 'neutral'
  summary: string
  detailNote: string
}

export function describeLedgerEntry(entry: ApiCreditLedgerEntry): LedgerDisplay {
  const bizLabel = entry.bizType === 'ORDER'
    ? '订单'
    : entry.bizType === 'WELCOME'
      ? '新用户注册礼赠'
      : entry.bizType === 'TASK'
        ? '创作任务'
        : entry.bizType
  switch (entry.action) {
    case 'GRANT': {
      const amount = Math.abs(entry.deltaAvailable)
      return {
        label: entry.bizType === 'WELCOME' ? '新手礼赠' : '到账',
        tone: 'success',
        summary: entry.bizType === 'WELCOME' ? `新手体验算力 +${amount} 点` : `算力到账 +${amount} 点`,
        detailNote: `${bizLabel}发放，可用余额 +${amount} 点。`
      }
    }
    case 'FREEZE': {
      const amount = Math.abs(entry.deltaFrozen || entry.deltaAvailable)
      return {
        label: '冻结',
        tone: 'warning',
        summary: `任务冻结 ${amount} 点`,
        detailNote: `提交创作任务时从可用余额转入冻结（可用 -${amount} 点，冻结 +${amount} 点）。`
      }
    }
    case 'CONSUME': {
      const amount = Math.abs(entry.deltaConsumed || entry.deltaFrozen)
      return {
        label: '消费',
        tone: 'info',
        summary: `从冻结中扣除 ${amount} 点`,
        detailNote: `作品成功交付，从冻结算力中完成结算（冻结 -${amount} 点，累计消费 +${amount} 点，不会二次扣减可用余额）。`
      }
    }
    case 'RELEASE': {
      const amount = Math.abs(entry.deltaAvailable || entry.deltaFrozen)
      return {
        label: '解冻',
        tone: 'neutral',
        summary: `任务返还 +${amount} 点`,
        detailNote: `任务取消或未完成，已将原冻结的 ${amount} 点全额返还至可用余额。`
      }
    }
    default: {
      return {
        label: entry.action,
        tone: 'neutral',
        summary: `可用 ${entry.deltaAvailable >= 0 ? '+' : ''}${entry.deltaAvailable} / 冻结 ${entry.deltaFrozen >= 0 ? '+' : ''}${entry.deltaFrozen}`,
        detailNote: `${bizLabel}算力变动记录。`
      }
    }
  }
}
