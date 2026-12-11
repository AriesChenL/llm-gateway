<script setup lang="ts">
import { useRoute, useRouter } from 'vue-router'
import { adminToken } from './api'

const route = useRoute()
const router = useRouter()

const menu = [
  { path: '/stats', label: '监控统计' },
  { path: '/logs', label: '请求 Trace' },
  { path: '/channels', label: '渠道' },
  { path: '/models', label: '模型价格' },
  { path: '/users', label: '用户与密钥' },
]

function logout() {
  adminToken.clear()
  router.push('/login')
}
</script>

<template>
  <router-view v-if="route.path === '/login'" />
  <el-container v-else class="layout">
    <el-aside width="200px" class="aside">
      <div class="brand">LLM Gateway</div>
      <el-menu :default-active="route.path" router>
        <el-menu-item v-for="m in menu" :key="m.path" :index="m.path">{{ m.label }}</el-menu-item>
      </el-menu>
    </el-aside>
    <el-container>
      <el-header class="header">
        <h2>{{ route.meta.title }}</h2>
        <el-button text @click="logout">退出</el-button>
      </el-header>
      <el-main><router-view /></el-main>
    </el-container>
  </el-container>
</template>

<style>
body { margin: 0; }
.layout { height: 100vh; }
.aside { border-right: 1px solid var(--el-border-color-light); }
.aside .el-menu { border-right: none; }
.brand { padding: 20px; font-weight: 600; font-size: 18px; }
.header { display: flex; align-items: center; justify-content: space-between;
  border-bottom: 1px solid var(--el-border-color-light); }
.header h2 { margin: 0; font-size: 18px; font-weight: 500; }
.toolbar { display: flex; gap: 12px; margin-bottom: 16px; align-items: center; flex-wrap: wrap; }
</style>
