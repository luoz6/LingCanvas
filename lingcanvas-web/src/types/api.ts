// ============================================================================
// LingCanvas API & Domain Types (1:1 aligned with backend Java controllers)
// All business IDs & cursors are strings; amounts are integer fen; credits &
// versions are integers; timestamps are ISO-8601 UTC strings.
// ============================================================================

export interface AuthSession {
  userId: string
  code: string
  token: string
  mobile: string
  maskedLabel: string
}

export interface LoginResponse {
  userId: string
  token: string
  code: string
}

// --- Catalog (/api/applications, /api/packages, /api/campaigns) ---

export interface ApiApplication {
  appId: string
  title: string
  description: string | null
  cover: string | null
  modelIds: string[]
}

export interface ApplicationViewModel extends ApiApplication {
  coverUrl: string | null
  examplePrompt: string
  placeholderPrompt: string
  guidanceHint: string
}

export interface ApiCreditPackage {
  packageId: string
  version: number
  priceFen: number
  credits: number
}

export interface CreditPackageViewModel extends ApiCreditPackage {
  title: string
  subtitle: string
  recommended?: boolean
}

export interface ApiCampaign {
  campaignId: string
  packageId: string
  packageVersion: number
  priceFen: number
  credits: number
  startAt: string
  endAt: string
  available: number
  admissionAvailable?: boolean
}

export interface CampaignCursor {
  afterStartAt: string
  afterCampaignId: string
}

export type CampaignPhase = 'UPCOMING' | 'ACTIVE' | 'SOLD_OUT' | 'PAUSED'

export interface CampaignViewModel extends ApiCampaign {
  title: string
  originalPriceFen: number | null
  phase: CampaignPhase
}

// --- Credits (/api/credits, /api/credits/ledger) ---

export interface ApiCreditBalance {
  available: number
  frozen: number
  granted: number
  consumed: number
}

export type LedgerAction = 'GRANT' | 'FREEZE' | 'CONSUME' | 'RELEASE'

export interface ApiCreditLedgerEntry {
  ledgerId: string
  bizType: string
  bizId: string
  action: LedgerAction | string
  deltaAvailable: number
  deltaFrozen: number
  deltaConsumed: number
  createdAt: string
}

// --- Purchases & Orders (/api/purchases, /api/orders) ---

export type PurchaseOrderType = 'NORMAL' | 'SECKILL'

export interface PurchaseSubmitPayload {
  orderType: PurchaseOrderType
  packageId: string
  campaignId: string | null
  packageVersion: number
  campaignPriceFen?: number
}

export interface ApiPurchaseAccepted {
  requestId: string
  purchaseNo: string
}

export type OrderStatus = 'QUEUED' | 'REJECTED' | 'ACCEPTED' | 'PENDING_PAYMENT' | 'CLOSING' | 'PAID' | 'CLOSED'
export type FulfillmentStatus = 'NONE' | 'PENDING' | 'GRANTED'

export interface ApiPurchaseStatus {
  requestId: string
  purchaseNo: string
  orderNo: string | null
  orderStatus: OrderStatus | string
  fulfillmentStatus: FulfillmentStatus | string
  rejectionCode?: string | null
  expireAt: string | null
  amountFen: number
  credits: number
}

export interface ApiPurchaseHistoryItem {
  requestId: string
  purchaseNo: string
  orderNo: string | null
  orderType: PurchaseOrderType
  packageId: string
  amountFen: number
  credits: number
  orderStatus: OrderStatus | null
  fulfillmentStatus: FulfillmentStatus | null
  createdAt: string
  expireAt: string | null
  lookupStatus: 'AVAILABLE' | 'UNAVAILABLE'
  rejectionCode?: string | null
}

export interface ApiPurchaseHistoryPage {
  items: ApiPurchaseHistoryItem[]
  nextCursor: string | null
}

export interface ApiPaymentResult {
  orderNo: string
  paymentNo: string
  status: 'PAID' | 'PAYING' | 'UNKNOWN' | 'CLOSING' | 'CLOSED' | string
  channel?: 'MOCK' | 'ALIPAY_SANDBOX' | string | null
  payAction?: 'REDIRECT_FORM' | string | null
  payPayload?: string | null
}

export interface ApiPaymentChannels {
  mockEnabled: boolean
  alipaySandboxEnabled: boolean
  defaultChannel: 'MOCK' | 'ALIPAY_SANDBOX' | string
}

export interface LocalPurchaseRecord {
  requestId: string
  purchaseNo: string
  orderNo?: string | null
  orderType: PurchaseOrderType
  packageId: string
  packageTitle: string
  campaignId?: string
  amountFen: number
  credits: number
  orderStatus: string
  fulfillmentStatus: string
  createdAt: string
}

// --- Creation Quotes & Tasks (/api/models/{id}/quote, /api/tasks) ---

export interface ApiModelQuote {
  modelId: string
  pricingVersion: number
  costCredits: number
}

export interface ModelQuoteViewModel extends ApiModelQuote {
  modelName: string
  badgeText: string
  maxPromptLength: number
  width: number
  height: number
}

export type RoutingPolicy = 'FIXED' | 'AUTO' | 'FAST' | 'ECONOMY'

export interface RoutingSelection {
  routingPolicy?: RoutingPolicy
  capabilityVersion?: string
}

export interface ModelCapabilities {
  modelId: string
  mode: 'DEMO' | 'LIVE'
  sizes: { width: number; height: number }[]
  maxPromptLength: number
  strategies: RoutingPolicy[]
  maxBatchSize: number
  capabilityVersion: string
}

export interface TaskSubmitPayload extends RoutingSelection {
  sourceTaskId?: string
  sourcePostId?: string
  sourceRevision?: number
  modelId: string
  pricingVersion: number
  prompt: string
  width: number
  height: number
}

export interface ApiTaskAccepted {
  requestId: string
  taskId: string
  status: string
  costCredits: number
}

export type TaskStatus =
  | 'QUEUED'
  | 'SUBMITTING'
  | 'RUNNING'
  | 'DELIVERING'
  | 'UNKNOWN'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'

export interface ApiTaskAsset {
  assetId: string
  imageIndex: number
  mediaType: string
}

export interface ApiTaskView {
  taskId: string
  status: TaskStatus
  costCredits: number
  createdAt: string
  assets: ApiTaskAsset[]
  batchId?: string | null
  style?: string | null
  styleLabel?: string | null
  reason?: string | null
  templateId?: string | null
  templateTitle?: string | null
  appTitle?: string | null
  subjectSummary?: string | null
}

// --- Assets, Sharing & Favorites ---

export type AuditStatus = 'UNREVIEWED' | 'PENDING' | 'APPROVED' | 'REJECTED' | 'BLOCKED'
export type VisibilityStatus = 'PRIVATE' | 'PUBLIC'

export interface ApiAssetSharing {
  assetId: string
  directPublish?: boolean
  version: number
  auditStatus: AuditStatus
  publicReason?: string
  canAppeal?: boolean
  visibility: VisibilityStatus
  sharePath: string | null
}

export interface ApiSavedFavorite {
  assetId: string
}

export interface ApiFavoriteItem {
  assetId: string
  sharePath: string
  savedAt: string
}

export interface ApiFavoritesPage {
  items: ApiFavoriteItem[]
  nextBefore: string | null
}

// --- UI Feedback ---

export type ToastTone = 'neutral' | 'success' | 'warning' | 'danger'

export interface ToastItem {
  id: string
  message: string
  tone: ToastTone
}
