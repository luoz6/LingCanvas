<script setup>
import { ref, watch, computed } from 'vue';
import { useRoute } from 'vue-router';
import {
  LayoutGrid,
  PenTool,
  Images,
  Heart,
  Zap,
  Eye,
  EyeOff,
  SlidersHorizontal,
  ChevronDown,
  LogOut,
  Check,
  FlaskConical,
} from 'lucide-vue-next';
import { tab, me, login, signIn, exit, toast, sim, reset, notice, online } from './store';
import Modal from './Modal.vue';
const route = useRoute();
const nav = [
  ['/', '应用广场', '广场', LayoutGrid],
  ['/create', '创作', '创作', PenTool],
  ['/library', '任务与作品', '作品', Images],
  ['/favorites', '我的收藏', '收藏', Heart],
];
const simple = computed(() => route.name === '作品分享');
const panel = ref('');
const phone = ref(''),
  password = ref(''),
  visible = ref(false),
  error = ref('');
watch(login, (v) => {
  if (v) {
    panel.value = '';
    phone.value = tab.expired || '13800000001';
    password.value = 'demo';
    visible.value = false;
    error.value = '';
  }
});
function submit() {
  if (!/^1\d{10}$/.test(phone.value)) error.value = '请输入 11 位演示手机号';
  else if (password.value.length < 4) error.value = '演示密码至少需要 4 位';
  else if (!online()) error.value = '网络不可用，请恢复网络后重试';
  else signIn(phone.value);
}
const choices = [
  ['task', '新任务', ['正常', '保持排队', '失败', '核对中']],
  ['order', '新订单', ['正常', '支付未知', '快速过期', '迟到支付']],
  ['sale', '购买反馈', ['正常', '抢购繁忙', '售罄', '已购买', '已有订单', '套餐调价']],
];
const toggles = {
  offline: '模拟断网',
  loading: '余额加载中',
  price: '模型调价至 15 点',
  unavailable: '模型不可用',
  broken: '图片加载失败',
  lateCancel: '取消排队时已开始',
  reject: '下次审核未通过',
  conflict: '分享版本冲突',
  hideSale: '隐藏活动',
};
</script>
<template>
  <header>
    <div class="wrap bar">
      <RouterLink class="brand" to="/">
        <img src="/mark.svg" alt="" />
        灵绘
        <span>LingCanvas</span>
      </RouterLink>
      <nav v-if="!simple">
        <RouterLink
          v-for="[url, title, short, icon] in nav"
          :key="url"
          :to="url"
          :class="{
            active:
              route.name === title ||
              (url === '/library' && route.params.id && route.name === '作品详情'),
          }"
        >
          <component :is="icon" />
          <span>{{ title }}</span>
          <b>{{ short }}</b>
        </RouterLink>
      </nav>
      <div class="inline account">
        <RouterLink v-if="simple" to="/create" class="link">
          <PenTool />
          进入创作
        </RouterLink>
        <RouterLink v-else to="/credits" class="balance">
          <Zap fill="currentColor" />
          {{ !me ? '算力套餐' : sim.loading ? '可用 — 点' : '可用 ' + me.balance + ' 点' }}
        </RouterLink>
        <button v-if="!me" class="primary small" @click="login = '登录后可生成图片、购买算力和收藏作品'">
          登录
        </button>
        <button v-else class="user" aria-label="账号" @click="panel = '账号'">
          <span>{{ tab.phone.slice(-2) }}</span>
          <ChevronDown />
        </button>
      </div>
    </div>
  </header>
  <div v-if="sim.offline || tab.expired" class="warn center">
    {{ sim.offline ? '网络不可用，请恢复连接后重试' : '登录已过期，重新登录后可继续' }}
    <button class="link" @click="sim.offline ? (sim.offline = false) : (login = '重新登录，继续创作')">
      {{ sim.offline ? '恢复网络' : '重新登录' }}
    </button>
  </div>
  <main class="wrap"><RouterView :key="route.path" /></main>
  <footer class="wrap row">
    <span>灵绘 LingCanvas · 演示环境</span>
    <button class="link muted" @click="panel = '演示设置'">
      <SlidersHorizontal />
      演示设置
    </button>
  </footer>
  <div v-if="toast" class="toast" role="status">{{ toast }}</div>
  <div v-if="notice" class="toast notice inline">
    <RouterLink :to="'/works/' + notice" @click="notice = ''">另一张作品已完成 · 查看</RouterLink>
    <button aria-label="关闭提示" @click="notice = ''">×</button>
  </div>

  <Modal v-if="login" title="登录灵绘" @close="login = ''">
    <form class="stack" @submit.prevent="submit">
      <p>{{ login }}</p>
      <label>
        手机号
        <input v-model.trim="phone" type="tel" maxlength="11" autocomplete="off" />
      </label>
      <label>
        密码
        <div class="password">
          <input v-model="password" :type="visible ? 'text' : 'password'" autocomplete="off" />
          <button
            type="button"
            class="icon"
            :aria-label="visible ? '隐藏密码' : '显示密码'"
            @click="visible = !visible"
          >
            <EyeOff v-if="visible" />
            <Eye v-else />
          </button>
        </div>
      </label>
      <small class="hint">
        <FlaskConical />
        已填入演示账号，可改用其他虚拟手机号。请勿输入真实密码。
      </small>
      <p v-if="error" class="danger" role="alert">{{ error }}</p>
      <button
        v-if="sim.offline"
        type="button"
        class="secondary"
        @click="
          () => {
            sim.offline = false;
            error = '';
          }
        "
      >
        恢复网络
      </button>
      <button v-else class="primary">登录</button>
    </form>
  </Modal>
  <Modal v-else-if="panel === '账号'" title="演示账号" @close="panel = ''">
    <div class="row">
      {{ tab.phone }}
      <small>冻结 {{ me?.frozen }} 点</small>
    </div>
    <RouterLink class="secondary" to="/credits" @click="panel = ''">算力中心</RouterLink>
    <RouterLink class="secondary" to="/favorites" @click="panel = ''">我的收藏</RouterLink>
    <button
      class="link danger"
      @click="
        () => {
          exit();
          panel = '';
        }
      "
    >
      <LogOut />
      退出登录并清空草稿
    </button>
  </Modal>
  <Modal v-else-if="panel === '演示设置'" title="演示设置" @close="panel = ''">
    <label v-for="[key, label, values] in choices" :key="key">
      {{ label }}
      <select v-model="sim[key]">
        <option v-for="v in values" :key="v">{{ v }}</option>
      </select>
    </label>
    <small>快速过期与迟到支付使用 10 秒付款窗口。核对中或排队的任务可在切回正常后刷新进度。</small>
    <div class="checks">
      <label v-for="(v, k) in toggles" :key="k">
        <input v-model="sim[k]" type="checkbox" />
        {{ v }}
      </label>
    </div>
    <button v-if="me" class="secondary" @click="exit(true)">模拟登录过期</button>
    <div class="row">
      <button class="link danger" @click="panel = '重置'">重置演示数据</button>
      <button class="primary" @click="panel = ''">
        <Check />
        完成
      </button>
    </div>
  </Modal>
  <Modal v-else-if="panel" title="重置演示数据？" @close="panel = ''">
    <p>将清空本机原型的全部演示账号、作品、订单和收藏。</p>
    <button
      class="primary"
      @click="
        () => {
          reset();
          panel = '';
        }
      "
    >
      确认重置
    </button>
  </Modal>
</template>
