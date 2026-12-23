import { ApiError } from '@/api/http'

const CODE_MESSAGES: Record<string, string> = {
  // Purchase & Campaign
  PRICE_CHANGED: '价格已更新，请确认最新价格后继续。',
  CAPABILITY_CHANGED: '模型能力已更新，请核对选路策略后重新确认。',
  PACKAGE_UNAVAILABLE: '该套餐已下架或暂不可用，请刷新套餐列表。',
  CAMPAIGN_UNAVAILABLE: '该限时活动已下架或不存在。',
  CAMPAIGN_SOLD_OUT: '本场已售罄，请返回查看其他算力套餐。',
  CAMPAIGN_NOT_OPEN: '活动尚未开始或已结束，请核对活动时间。',
  CAMPAIGN_BUSY: '当前抢购人数较多，请稍后再试。',
  CAMPAIGN_ADMISSION_UNAVAILABLE: '活动排队服务暂不可用，请稍后重试。',
  ALREADY_RESERVED: '你已有本场活动订单正在处理中。',
  ALREADY_PURCHASED: '你已购买过本场活动套餐，每人限购一次。',
  IDEMPOTENCY_CONFLICT: '本次请求号已有原购买记录，请先核对原购买。',
  PURCHASE_RESULT_UNKNOWN: '购买结果暂未确认，请保留原请求号并先核对购买记录。',
  QUEUE_EXPIRED: '排队等待已超时，本次未生成订单。',
  PURCHASE_NOT_FOUND: '未找到该购买记录，请确认当前登录账号。',

  // Order & Payment
  ORDER_NOT_FOUND: '未找到该订单，请返回算力中心核对。',
  ORDER_NOT_PAYABLE: '订单当前不可支付，正在刷新最新订单状态。',
  PAYMENT_CONFLICT: '支付状态已变化，请刷新进度确认，请勿重复付款。',
  PAYMENT_NOT_ALLOWED: '当前订单暂不可发起支付，请刷新进度。',
  STATUS_UNAVAILABLE: '暂时无法确认结果，请保留当前页面稍后刷新。',

  // Creation & Models
  MODEL_UNAVAILABLE: '当前模型暂不可用，你的画面描述已保留。',
  INSUFFICIENT_CREDITS: '可用算力不足，请补充算力后再发起生成。',
  TRIAL_LIMIT: '当前模型的试用额度已用完，你的画面描述已保留。',
  PROMPT_TOO_LONG: '画面描述超出当前模型字数上限，请精简后重试。',
  INVALID_TASK_INPUT: '任务参数无效，请检查画面描述内容。',
  TASK_NOT_FOUND: '未找到该创作任务。',
  SOURCE_UNAVAILABLE: '同款来源已更新或撤回。你可以保留参数，移除来源关联后重新确认。',
  TASK_BACKLOG_LIMIT: '未完成图片已达上限，请等待当前任务处理。',
  BATCH_BACKLOG_LIMIT: '未完成批次已达上限，请等待当前批次处理。',

  // Asset & Sharing
  ASSET_NOT_FOUND: '未找到该作品，或该分享链接已失效。',
  ASSET_UNAVAILABLE: '图片暂时加载失败，请稍后重试。',
  ASSET_VERSION_CHANGED: '作品状态已更新，请确认最新状态后再操作。',
  ASSET_NOT_SUBMITTABLE: '作品当前状态不支持提交审核，已为你刷新最新状态。',
  ASSET_NOT_PUBLISHABLE: '作品当前状态不支持发布，请确认审核状态。',
  ASSET_NOT_PUBLISHED: '作品当前已为私有状态，无需重复撤回。',

  AUTH_RATE_LIMIT: '尝试次数过多，请稍后再试。',
  CAPTCHA_REQUIRED: '请先完成滑块人机验证。',
  CAPTCHA_INVALID: '人机验证已失效，请重新完成滑块验证。',
  CAPTCHA_FAILED: '拼图未对齐，请重试。',
  CAPTCHA_EXPIRED: '验证码已失效，请刷新后重试。',
  CAPTCHA_UNAVAILABLE: '人机验证暂不可用，请稍后重试。'
}

export function purchaseRejectionMessage(code?: string | null): string {
  return (code && CODE_MESSAGES[code]) || '本次未取得购买名额，请重新查看活动。'
}

export function formatApiErrorMessage(err: unknown, fallback = '暂时无法确认结果，稍后再查。'): string {
  if (err instanceof ApiError) {
    if (err.code === 'INVALID_CREDENTIALS') return '手机号或密码不正确。'
    if (err.status === 401) {
      return '登录已过期，重新登录后可继续。'
    }
    if (err.status === 429) {
      return CODE_MESSAGES[err.code] || '当前请求较多，请稍后再试。'
    }
    if (err.code && CODE_MESSAGES[err.code]) {
      return CODE_MESSAGES[err.code]
    }
    if (err.status === 0 || err.status >= 500) return fallback
    if (err.message && err.message !== err.code && /[\u4e00-\u9fff]/.test(err.message)) {
      return err.message
    }
  }
  return fallback
}
