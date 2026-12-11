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
    // api() already cleared the token and showed the reason
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login">
    <el-card class="card">
      <h2>LLM Gateway 管理后台</h2>
      <el-form @submit.prevent="login">
        <el-form-item label="管理员 Token">
          <el-input v-model="token" type="password" show-password placeholder="GATEWAY_ADMIN_TOKEN" />
        </el-form-item>
        <el-button type="primary" native-type="submit" :loading="loading" style="width: 100%">登录</el-button>
      </el-form>
    </el-card>
  </div>
</template>

<style scoped>
.login { height: 100vh; display: flex; align-items: center; justify-content: center;
  background: var(--el-fill-color-light); }
.card { width: 380px; }
h2 { margin-top: 0; font-weight: 500; }
</style>
