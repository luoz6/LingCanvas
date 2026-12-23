import type { RoutingPolicy, RoutingSelection } from './api'

export interface CreationTemplate {
  templateId: string
  appId: string
  version: number
  title: string
  cover: string
  fields: { key: string; label: string; required: boolean; maxLength: number }[]
  styles: { key: string; label: string; description: string; image?: string }[]
  category?: string
  ideas?: Record<string, string>[]
  recommended?: string[]
  example: { description: string; fields: Record<string, string>; source: string }
  modelIds: string[]
}

export interface TemplateModel {
  unitCredits?: number
  modelId: string
  mode: 'DEMO' | 'WAN_TRIAL'
  maxBatchSize: number
  maxPromptLength: number
  strategies?: RoutingPolicy[]
  capabilityVersion?: string
}

export interface BatchPreviewInput extends RoutingSelection {
  templateId: string
  templateVersion: number
  modelId: string
  fields: Record<string, string>
  styles: string[]
  sourceTaskId?: string
}

export interface BatchPreview {
  templateVersion: number
  pricingVersion: number
  unitCredits: number
  totalCredits: number
  width: number
  height: number
  items: { index: number; style: string; prompt: string }[]
  previewHash: string
}

export interface BatchSubmission extends BatchPreviewInput {
  pricingVersion: number
  previewHash: string
}

export interface BatchAccepted {
  requestId: string
  batchId: string
  totalCredits: number
  items: { index: number; taskId: string }[]
}

export interface BatchDetail {
  batchId: string
  createdAt: string
  status: string
  total: number
  succeeded: number
  failed: number
  cancelled: number
  pending: number
  totalCredits: number
  frozenCredits: number
  consumedCredits: number
  releasedCredits: number
  templateId?: string | null
  templateTitle?: string | null
  appTitle?: string | null
  subjectSummary?: string | null
  items: { index: number; taskId: string; style: string; styleLabel?: string; status: string; costCredits: number; assetId?: string; reason?: string }[]
}

export type BatchSummary = Omit<BatchDetail, 'items'>

export interface CreationAsset {
  assetId: string
  taskId: string
  batchId?: string
  createdAt: string
  mediaType: string
}

export interface CreationPage<T> {
  items: T[]
  nextCursor: string | null
}

export interface TaskRecipe {
  modelId: string
  prompt: string
  width: number
  height: number
  templateId?: string
  templateVersion?: number
  style?: string
  sourceTaskId?: string
}
