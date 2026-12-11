<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { adminToken, api } from '../api'

const router = useRouter()
const token = ref('')
const loading = ref(false)

async function login() {
  if (!token.value.trim()) return
  adminToken.set(token.value.trim())
  loading.value = true
  try {
    await api('GET', '/models')
    router.push('/stats')
  } catch {
    // api() 已经清掉 token 并提示了原因
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <main class="login">
    <section class="card glass">
      <span class="mark" aria-hidden="true">G</span>
      <h1>LLM Gateway</h1>
      <p class="sub">用部署时设置的管理员 Token 登录</p>
      <el-form @submit.prevent="login">
        <el-form-item>
          <el-input v-model="token" type="password" show-password size="large" placeholder="GATEWAY_ADMIN_TOKEN"
            aria-label="管理员 Token" autofocus />
        </el-form-item>
        <el-button type="primary" native-type="submit" size="large" :loading="loading" class="submit">登录</el-button>
      </el-form>
    </section>
  </main>
</template>

<style scoped>
.login {
  position: relative;
  z-index: 2;
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: 24px;
  box-sizing: border-box;
}

.card {
  width: min(400px, 100%);
  border-radius: 28px;
  padding: 36px 32px 30px;
  box-sizing: border-box;
}

.mark {
  width: 48px;
  height: 48px;
  border-radius: 15px;
  display: grid;
  place-items: center;
  font-family: var(--font-mono);
  font-size: 22px;
  font-weight: 600;
  color: var(--accent-ink);
  background: linear-gradient(145deg, color-mix(in srgb, var(--accent) 80%, white), var(--accent));
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.45), 0 10px 24px -10px color-mix(in srgb, var(--accent) 80%, transparent);
}

h1 { margin: 22px 0 6px; font-size: 26px; font-weight: 600; letter-spacing: -0.03em; }
.sub { margin: 0 0 24px; color: var(--ink-3); font-size: 14px; }
.submit { width: 100%; }
</style>
