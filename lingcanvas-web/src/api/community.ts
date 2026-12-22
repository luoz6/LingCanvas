import { requestJson } from './http'

export const communityTags = [
  { key: 'daylight', label: '自然侧光' }, { key: 'minimal', label: '纯色极简' },
  { key: 'warm', label: '暖调木桌' }, { key: 'studio', label: '柔光棚拍' },
  { key: 'editorial', label: '杂志构图' }, { key: 'contrast', label: '明暗对比' },
  { key: 'watercolor', label: '透明水彩' }, { key: 'ink', label: '墨线速写' },
  { key: 'gouache', label: '哑光水粉' }, { key: 'collage', label: '剪纸拼贴' },
  { key: 'pastel', label: '柔和粉彩' }, { key: 'poster', label: '复古海报' }
] as const

export interface OwnedPost {
  postId?: string
  shareVersion: number
  revision: number
  listed: boolean
  allowRemix: boolean
  title: string
  category: string
  tags: string[]
  status: string
  publicReason?: string
  thumbnailStatus?: string
  enabled: boolean
  alias: string
}

export interface PostInput {
  publishNow?: boolean
  shareVersion: number
  revision: number
  listed: boolean
  allowRemix?: boolean
  title?: string
  category?: string
  tags?: string[]
}

export function fetchOwnedPost(assetId: string, signal: AbortSignal) {
  return requestJson<OwnedPost>(`/api/assets/${encodeURIComponent(assetId)}/post`, { auth: true, signal })
}

export function configurePost(assetId: string, body: PostInput, signal: AbortSignal) {
  return requestJson<OwnedPost>(`/api/assets/${encodeURIComponent(assetId)}/post`, { method: 'PUT', auth: true, body, signal })
}

export interface CommunityCard {
  postId: string
  title: string
  alias: string
  category: 'ILLUSTRATION' | 'PRODUCT'
  tags: string[]
  thumbUrl: string
  width: number
  height: number
  likeCount: number
  canRemix: boolean
  publishedAt: string
  revision: number
}

export interface CommunityDetail extends CommunityCard {
  sharePath: string
}

export function fetchCommunityPosts(category: string, tag: string, cursor: string | undefined, signal: AbortSignal,
                                    sort = 'new') {
  const query = new URLSearchParams()
  if (sort === 'hot') query.set('sort',sort)
  if (category) query.set('category',category)
  if (tag) query.set('tag',tag)
  if (cursor) query.set('cursor',cursor)
  return requestJson<{ items: CommunityCard[]; nextCursor: string | null; sort: 'new' | 'hot'; fallback?: string }>(
    `/api/community/posts?${query}`, { signal })
}

export function fetchCommunityPost(postId: string, signal: AbortSignal) {
  return requestJson<CommunityDetail>(`/api/community/posts/${encodeURIComponent(postId)}`, { signal })
}

export interface CommunityRecipe {
  postId: string
  revision: number
  prompt: string
  modelId: string
  width: number
  height: number
}

export function fetchCommunityRecipe(postId: string, revision: number, signal: AbortSignal) {
  return requestJson<CommunityRecipe>(`/api/community/posts/${encodeURIComponent(postId)}/recipe?revision=${revision}`, { auth: true, signal })
}

export function fetchCommunityPersonal(postId: string, signal: AbortSignal) {
  return requestJson<{ liked: boolean; favorited: boolean }>(`/api/community/posts/${encodeURIComponent(postId)}/me`, { auth: true, signal })
}

export function setCommunityLike(postId: string, liked: boolean, signal: AbortSignal) {
  return requestJson<{ liked: boolean; likeCount: number }>(`/api/community/posts/${encodeURIComponent(postId)}/like`,
    { method: liked ? 'PUT' : 'DELETE', auth: true, signal })
}
