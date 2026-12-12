<script setup lang="ts">
withDefaults(defineProps<{
  open: boolean
}>(), {
  open: false,
})
</script>

<template>
  <div
    class="collapse-grid"
    :class="{ 'is-open': open }"
    :aria-hidden="!open || undefined"
    :inert="!open"
  >
    <div class="collapse-grid__inner">
      <slot />
    </div>
  </div>
</template>
