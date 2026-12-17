<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import { PhEye, PhEyeSlash, PhPhone, PhUserPlus, PhX } from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'

const authStore = useAuthStore()
const uiStore = useUiStore()
const registering = ref(false)
const mobile = ref('')
const password = ref('')
const showPassword = ref(false)
const errorText = ref('')
const submitting = ref(false)
const phoneInputRef = ref<HTMLInputElement | null>(null)
const passwordInputRef = ref<HTMLInputElement | null>(null)
let lastActiveElement: HTMLElement | null = null

function setMode(register: boolean) {
  registering.value = register
  password.value = ''
  showPassword.value = false
  errorText.value = ''
  void nextTick(() => {
    const field = /^1[0-9]{10}$/.test(mobile.value) ? passwordInputRef : phoneInputRef
    field.value?.focus()
  })
}

watch(
  () => uiStore.loginModal.open,
  (open) => {
    if (open) {
      lastActiveElement = document.activeElement as HTMLElement | null
      setMode(false)
    } else {
      password.value = ''
      mobile.value = ''
      lastActiveElement?.focus()
      lastActiveElement = null
    }
  }
)

function close() {
  if (!submitting.value) uiStore.closeLoginModal()
}

async function submit() {
  if (submitting.value) return
  errorText.value = ''
  submitting.value = true
  try {
    const credentials = { mobile: mobile.value, password: password.value }
    const result = registering.value
      ? await authStore.registerWithPassword(credentials)
      : await authStore.loginWithPassword(credentials)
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
      <div class="modal-card">
        <div class="modal-head">
          <div>
            <h2 id="login-modal-title" class="modal-title">{{ registering ? '注册灵绘账号' : '登录灵绘' }}</h2>
            <p v-if="!registering" class="modal-desc">{{ uiStore.loginModal.reason }}</p>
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
            :disabled="submitting"
            class="modal-tab"
            :class="{ active: !registering }"
            @click="registering && setMode(false)"
          >
            <PhPhone :size="15" />
            <span>手机号登录</span>
          </button>
          <button
            type="button"
            :aria-pressed="registering"
            :disabled="submitting"
            class="modal-tab"
            :class="{ active: registering }"
            @click="!registering && setMode(true)"
          >
            <PhUserPlus :size="15" />
            <span>注册账号</span>
          </button>
        </div>

        <form class="modal-body" @submit.prevent="submit">
          <div class="field-group">
            <label for="login-phone" class="field-label">手机号</label>
            <input
              id="login-phone"
              ref="phoneInputRef"
              v-model="mobile"
              type="tel"
              autocomplete="username"
              :readonly="submitting"
              inputmode="numeric"
              class="field-input tabular-nums"
              placeholder="请输入 11 位手机号"
            />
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
            <span class="field-helper">
              {{ registering ? '注册成功后将自动登录，并保留你的创作草稿。' : '登录后将返回当前页面并保留输入，购买、生成和发布仍需你明确确认。' }}
            </span>
          </div>

          <div v-if="errorText" class="notice-banner danger" role="alert">
            <span>{{ errorText }}</span>
          </div>

          <button type="submit" class="btn btn-primary btn-lg btn-block" :disabled="submitting">
            {{ registering ? (submitting ? '注册中…' : '注册并登录') : (submitting ? '登录中…' : '登录并继续') }}
          </button>
        </form>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.modal-card {
  max-height: calc(100dvh - 32px);
  overflow-y: auto;
}

.modal-head {
  padding: 20px 24px 16px;
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.modal-title {
  margin: 0;
  font-size: 19px;
  font-weight: 600;
}

.modal-desc {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.icon-close {
  width: 36px;
  height: 36px;
  border-radius: var(--radius-md);
  border: none;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.icon-close:hover {
  background: var(--bg-canvas);
  color: var(--text-primary);
}

.modal-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
}

.modal-tab {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 44px;
  border: none;
  border-bottom: 2px solid transparent;
  background: transparent;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-secondary);
}

.modal-tab.active {
  background: var(--bg-surface);
  color: var(--brand-primary);
  border-bottom-color: var(--brand-primary);
}

.modal-body {
  padding: 20px 24px 24px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.password-wrap {
  position: relative;
}

.password-input {
  padding-right: 44px;
}

.password-toggle {
  position: absolute;
  top: 50%;
  right: 6px;
  transform: translateY(-50%);
  width: 34px;
  height: 34px;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.password-toggle:hover {
  background: var(--bg-canvas);
  color: var(--text-primary);
}
</style>
