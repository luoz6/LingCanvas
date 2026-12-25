<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { PhEnvelopeSimple, PhEye, PhEyeSlash, PhPaperPlaneTilt, PhUserPlus, PhX } from '@phosphor-icons/vue'
import SliderCaptchaModal from '@/components/SliderCaptchaModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/

const authStore = useAuthStore()
const uiStore = useUiStore()
const registering = ref(false)
const account = ref('')
const verifyCode = ref('')
const password = ref('')
const showPassword = ref(false)
const errorText = ref('')
const infoText = ref('')
const submitting = ref(false)
const sendingCode = ref(false)
const captchaOpen = ref(false)
const pendingCaptchaEmail = ref('')
const cooldown = ref(0)
const accountInputRef = ref<HTMLInputElement | null>(null)
const codeInputRef = ref<HTMLInputElement | null>(null)
const passwordInputRef = ref<HTMLInputElement | null>(null)
let lastActiveElement: HTMLElement | null = null
let cooldownTimer: number | null = null

function stopCooldown() {
  if (cooldownTimer !== null) {
    window.clearInterval(cooldownTimer)
    cooldownTimer = null
  }
}

function startCooldown(seconds: number) {
  stopCooldown()
  cooldown.value = Math.max(1, Math.floor(seconds))
  cooldownTimer = window.setInterval(() => {
    if (cooldown.value <= 1) {
      cooldown.value = 0
      stopCooldown()
    } else {
      cooldown.value -= 1
    }
  }, 1000)
}

function setMode(register: boolean) {
  registering.value = register
  captchaOpen.value = false
  pendingCaptchaEmail.value = ''
  password.value = ''
  verifyCode.value = ''
  showPassword.value = false
  errorText.value = ''
  infoText.value = ''
  void nextTick(() => {
    accountInputRef.value?.focus()
  })
}

function onWindowKeydown(event: KeyboardEvent) {
  if (event.key !== 'Escape') return
  if (!uiStore.loginModal.open || captchaOpen.value) return
  event.preventDefault()
  close()
}

watch(
  () => uiStore.loginModal.open,
  (open) => {
    if (open) {
      lastActiveElement = document.activeElement as HTMLElement | null
      window.addEventListener('keydown', onWindowKeydown)
      setMode(false)
    } else {
      window.removeEventListener('keydown', onWindowKeydown)
      captchaOpen.value = false
      pendingCaptchaEmail.value = ''
      password.value = ''
      verifyCode.value = ''
      account.value = ''
      infoText.value = ''
      errorText.value = ''
      lastActiveElement?.focus()
      lastActiveElement = null
    }
  },
  { immediate: true }
)

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown)
  stopCooldown()
})

function close() {
  if (!submitting.value && !sendingCode.value && !captchaOpen.value) uiStore.closeLoginModal()
}

function handleSendCode() {
  if (sendingCode.value || cooldown.value > 0) return
  errorText.value = ''
  infoText.value = ''
  const email = account.value.trim().toLowerCase()
  if (!EMAIL_RE.test(email)) {
    errorText.value = '请输入有效的电子邮箱地址（支持 QQ / 163 / Gmail 等）。'
    void nextTick(() => accountInputRef.value?.focus())
    return
  }
  pendingCaptchaEmail.value = email
  captchaOpen.value = true
}

async function handleCaptchaSuccess(captchaVerification: string) {
  captchaOpen.value = false
  if (sendingCode.value || cooldown.value > 0 || !registering.value || !uiStore.loginModal.open) return
  const targetEmail = pendingCaptchaEmail.value || account.value.trim().toLowerCase()
  pendingCaptchaEmail.value = ''
  errorText.value = ''
  infoText.value = ''
  sendingCode.value = true
  try {
    const result = await authStore.requestEmailCode(targetEmail, captchaVerification)
    if (!uiStore.loginModal.open) return
    if (result.ok) {
      startCooldown(result.cooldownSeconds ?? 60)
      infoText.value = '6 位验证码已发送至邮箱，5 分钟内有效（请留意收件箱或垃圾箱）。'
      void nextTick(() => codeInputRef.value?.focus())
    } else {
      if (result.switchToLogin) setMode(false)
      errorText.value = result.error || '验证码发送失败，请稍后重试。'
    }
  } finally {
    sendingCode.value = false
  }
}

async function submit() {
  if (submitting.value) return
  errorText.value = ''
  submitting.value = true
  try {
    const result = registering.value
      ? await authStore.registerWithEmail({
          email: account.value,
          verifyCode: verifyCode.value,
          password: password.value
        })
      : await authStore.loginWithAccount({
          account: account.value,
          password: password.value
        })
    if (result.switchToLogin) setMode(false)
    if (!result.ok) errorText.value = result.error || '请稍后再试。'
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <Teleport to="body">
    <div
      v-if="uiStore.loginModal.open"
      class="modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="login-modal-title"
      @click.self="close"
      @keydown.esc="close"
    >
      <div class="modal-card glass-modal">
        <div class="modal-head">
          <div>
            <h2 id="login-modal-title" class="modal-title">{{ registering ? '邮箱注册灵绘账号' : '登录灵绘' }}</h2>
            <p v-if="!registering" class="modal-desc">{{ uiStore.loginModal.reason }}</p>
            <p v-else class="modal-desc">使用邮箱验证码注册，新账号即赠 30 点体验算力。</p>
          </div>
          <button
            type="button"
            class="icon-close"
            :disabled="submitting"
            aria-label="关闭登录弹层"
            @click="close"
          >
            <PhX :size="18" />
          </button>
        </div>

        <div class="modal-tabs" role="group" aria-label="账号操作">
          <button
            type="button"
            :aria-pressed="!registering"
            :disabled="submitting || sendingCode"
            class="modal-tab"
            :class="{ active: !registering }"
            @click="registering && setMode(false)"
          >
            <PhEnvelopeSimple :size="15" />
            <span>邮箱登录</span>
          </button>
          <button
            type="button"
            :aria-pressed="registering"
            :disabled="submitting || sendingCode"
            class="modal-tab"
            :class="{ active: registering }"
            @click="!registering && setMode(true)"
          >
            <PhUserPlus :size="15" />
            <span>邮箱注册</span>
          </button>
        </div>

        <form class="modal-body" @submit.prevent="submit">
          <div class="field-group">
            <label for="login-account" class="field-label">电子邮箱</label>
            <input
              id="login-account"
              ref="accountInputRef"
              v-model="account"
              type="email"
              autocomplete="email"
              :readonly="submitting"
              class="field-input"
              :placeholder="registering ? '例如 name@qq.com 或 name@163.com' : '请输入注册邮箱'"
            />
          </div>

          <div v-if="registering" class="field-group">
            <label for="register-code" class="field-label">邮箱验证码</label>
            <div class="otp-row">
              <input
                id="register-code"
                ref="codeInputRef"
                v-model="verifyCode"
                type="text"
                inputmode="numeric"
                maxlength="6"
                autocomplete="one-time-code"
                :readonly="submitting"
                class="field-input tabular-nums otp-input"
                placeholder="6 位数字验证码"
              />
              <button
                type="button"
                class="btn btn-secondary otp-send-btn"
                :disabled="sendingCode || cooldown > 0 || submitting"
                @click="handleSendCode"
              >
                <PhPaperPlaneTilt v-if="!sendingCode && cooldown === 0" :size="15" />
                <span class="tabular-nums">
                  {{ sendingCode ? '发送中…' : cooldown > 0 ? `${cooldown}s 后重发` : '获取验证码' }}
                </span>
              </button>
            </div>
          </div>

          <div class="field-group">
            <label for="login-password" class="field-label">密码</label>
            <div class="password-wrap">
              <input
                id="login-password"
                v-model="password"
                :type="showPassword ? 'text' : 'password'"
                ref="passwordInputRef"
                :readonly="submitting"
                :autocomplete="registering ? 'new-password' : 'current-password'"
                class="field-input password-input"
                :placeholder="registering ? '请设置 8 至 128 位密码' : '请输入登录密码'"
              />
              <button
                type="button"
                class="password-toggle"
                :aria-label="showPassword ? '隐藏密码' : '显示密码'"
                @click="showPassword = !showPassword"
              >
                <PhEyeSlash v-if="showPassword" :size="18" />
                <PhEye v-else :size="18" />
              </button>
            </div>
          </div>

          <div v-if="infoText" class="notice-banner info" role="status">
            <span>{{ infoText }}</span>
          </div>

          <div v-if="errorText" class="notice-banner danger" role="alert">
            <span>{{ errorText }}</span>
          </div>

          <button type="submit" class="btn btn-primary btn-lg btn-block" :disabled="submitting">
            {{ registering ? (submitting ? '验证并注册中…' : '验证并注册登录') : (submitting ? '登录中…' : '登录并继续') }}
          </button>

          <div class="modal-foot-note">
            <template v-if="!registering">
              <span>首次使用灵绘？</span>
              <button type="button" class="foot-switch-btn" :disabled="submitting" @click="setMode(true)">
                邮箱注册即赠 30 点体验算力
              </button>
            </template>
            <template v-else>
              <span>密码需 8–128 位字符，作品默认仅自己可见。</span>
            </template>
          </div>
        </form>
      </div>
    </div>
  </Teleport>

  <SliderCaptchaModal
    :open="captchaOpen"
    @close="captchaOpen = false"
    @success="handleCaptchaSuccess"
  />
</template>

<style scoped>
.modal-card {
  max-height: calc(100dvh - 32px);
  overflow-y: auto;
}

.modal-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 20px 22px 14px;
}

.modal-title {
  margin: 0;
  font-size: 19px;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.modal-desc {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.icon-close {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  transition: background var(--transition-fast), color var(--transition-fast);
}

.icon-close:hover {
  background: var(--bg-muted);
  color: var(--text-primary);
}

.modal-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
  margin: 0 22px;
  padding: 4px;
  border-radius: 12px;
  background: var(--bg-muted);
}

.modal-tab {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 36px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13.5px;
  font-weight: 600;
  transition: background var(--transition-fast), color var(--transition-fast), box-shadow var(--transition-fast);
}

.modal-tab.active {
  background: var(--bg-surface);
  color: var(--text-primary);
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.08);
}

.modal-body {
  display: flex;
  flex-direction: column;
  gap: 15px;
  padding: 18px 22px 22px;
}

.otp-row {
  display: flex;
  gap: 8px;
}

.otp-input {
  flex: 1;
  letter-spacing: 0.14em;
  font-weight: 600;
}

.otp-input::placeholder {
  letter-spacing: normal;
  font-weight: 400;
}

.modal-foot-note {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--text-muted);
  text-align: center;
  padding-top: 2px;
}

.foot-switch-btn {
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 3px;
}

.foot-switch-btn:hover {
  color: var(--brand-hover);
}

.otp-send-btn {
  flex-shrink: 0;
  min-width: 118px;
  height: 42px;
  padding: 0 14px;
  font-size: 13px;
  font-weight: 600;
}

.password-wrap {
  position: relative;
}

.password-input {
  padding-right: 42px;
}

.password-toggle {
  position: absolute;
  right: 6px;
  top: 50%;
  transform: translateY(-50%);
  width: 32px;
  height: 32px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.password-toggle:hover {
  color: var(--text-primary);
  background: var(--bg-muted);
}
</style>
