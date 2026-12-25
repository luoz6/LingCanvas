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
    fallbackCoverUrl: '/samples/styles/watercolor.webp',
    placeholderPrompt: '描述画面主体、环境光线与插画质感，例如：山间的晨光穿过薄雾，近处有一座红色小屋。',
    examplePrompt: '山间的晨光穿过薄雾，近处有一座红色小屋，远处有松林与淡青色山脊，透明水彩插画质感。',
    guidanceHint: '建议包含主体、环境与画风三个要素。'
  },
  '102': {
    fallbackCoverUrl: '/samples/styles/daylight.webp',
    placeholderPrompt: '描述商品外观、摆放表面与光线方向，例如：白色陶瓷杯放在胡桃木桌面，窗边侧光，背景干净。',
    examplePrompt: '白色陶瓷杯放在浅米色石材台面，窗边自然侧光投下柔和树影，灰白肌理墙面背景干净克制。',
    guidanceHint: '建议明确商品材质、承托平面与光线方向。'
  },
  '103': {
    fallbackCoverUrl: '/samples/styles/breeze.webp',
    placeholderPrompt: '描述人物造型、光线与拍摄环境，例如：穿米白风衣的短发女性站在海边木栈道上，自然柔光。',
    examplePrompt: '穿米白风衣的短发成年女性站在海边木栈道上，海风轻拂发丝，清透浅蓝日光人像写真，浅景深。',
    guidanceHint: '建议说明人物穿搭、神态、景别与自然光方向。'
  },
  '104': {
    fallbackCoverUrl: '/samples/styles/sunny.webp',
    placeholderPrompt: '描述地貌景色、天气光线与构图远近，例如：群山环抱的碧蓝高山湖泊上，一叶白帆静静驶过。',
    examplePrompt: '群山环抱的碧蓝高山湖泊上，一叶小帆船静静驶过，远处雪山与层叠白云在清澈晴空下倒映水面。',
    guidanceHint: '建议点明核心景物、时段光线与远近层次。'
  },
  '105': {
    fallbackCoverUrl: '/samples/styles/nordic.webp',
    placeholderPrompt: '描述空间类型、布局材质与光线氛围，例如：北欧原木风明亮客厅，右侧落地窗，亚麻沙发居中。',
    examplePrompt: '北欧原木风明亮客厅，浅橡木地板与低矮茶几，右侧落地窗洒入柔和阳光，米白亚麻沙发与绿植点缀。',
    guidanceHint: '建议说明空间类型、主要材质与采光方向。'
  },
  '106': {
    fallbackCoverUrl: '/samples/styles/clay.webp',
    placeholderPrompt: '描述宠物种类、外形特征与趣味场景，例如：一只白胸小橘猫坐在春日微缩草地上好奇望向镜头。',
    examplePrompt: '一只白胸小橘猫坐在开满雏菊的微缩花园中好奇望向镜头，手捏黏土手作质感，柔和糖果色自然布光。',
    guidanceHint: '建议写出宠物品种、毛色特征、动作神态与质感风格。'
  },
  '107': {
    fallbackCoverUrl: '/samples/styles/mineral.webp',
    placeholderPrompt: '描述东方意境主体、山水层次与笔墨设色，例如：一只丹顶鹤展翅掠过青绿山水与蜿蜒溪谷。',
    examplePrompt: '一只丹顶鹤展翅掠过层峦叠嶂的青绿山水与蜿蜒河流，石青石绿矿物颜料配细金线勾勒，流云留白。',
    guidanceHint: '建议结合东方主体、山水意境与水墨/青绿/工笔技法。'
  },
  '108': {
    fallbackCoverUrl: '/samples/styles/gloss.webp',
    placeholderPrompt: '描述视觉主元素、材质光影与版式重心，例如：一颗温暖金橙色带环行星悬浮在深蓝几何山脊上方。',
    examplePrompt: '一颗温润磨砂金橙色带环行星悬浮在深蓝几何山脉上方，高级立体雕塑质感，极简干净无文字视觉主图。',
    guidanceHint: '建议突出核心视觉符号、材质反光与构图留白。'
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
