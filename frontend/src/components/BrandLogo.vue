<script setup lang="ts">
import { computed } from 'vue'

type BrandLogoSize = 16 | 24 | 32 | 44

const DEFAULT_RADIUS: Record<BrandLogoSize, number> = {
  16: 4,
  24: 6,
  32: 8,
  44: 12,
}

const props = withDefaults(
  defineProps<{
    size?: BrandLogoSize
    radius?: number
  }>(),
  {
    size: 32,
  },
)

const computedRadius = computed(() => props.radius ?? DEFAULT_RADIUS[props.size])
</script>

<template>
  <span
    class="brand-logo"
    :style="{
      width: `${props.size}px`,
      height: `${props.size}px`,
      borderRadius: `${computedRadius}px`,
    }"
    aria-hidden="true"
  >
    <svg viewBox="0 0 32 32" fill="none" class="brand-logo__svg">
      <path
        d="M8.5 10.5H11.6C13.6 10.5 14.6 12.2 15.8 16C14.6 19.8 13.6 21.5 11.6 21.5H8.5"
        stroke="currentColor"
        stroke-width="2.4"
        stroke-linecap="round"
        stroke-linejoin="round"
      />
      <path d="M16 16H23.2" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" />
      <path
        d="M19.8 12L23.8 16L19.8 20"
        stroke="currentColor"
        stroke-width="2.4"
        stroke-linecap="round"
        stroke-linejoin="round"
      />
      <circle cx="8.5" cy="10.5" r="1.75" fill="currentColor" />
      <circle cx="8.5" cy="21.5" r="1.75" fill="currentColor" />
      <circle cx="15.8" cy="16" r="2.35" fill="var(--brand-accent)" />
    </svg>
  </span>
</template>

<style scoped>
.brand-logo {
  display: inline-grid;
  place-items: center;
  flex: none;
  background: var(--primary-bg);
  color: var(--primary-ink);
}

.brand-logo__svg {
  width: 100%;
  height: 100%;
  display: block;
}
</style>
