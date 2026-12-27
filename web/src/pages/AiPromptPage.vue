<script setup lang="ts">
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import english from '../../../docs/ai-download.md?raw'
import chinese from '../../../docs/ai-download.zh-CN.md?raw'
import AppButton from '../components/AppButton.vue'
import IconCopy from '../components/icons/IconCopy.vue'
import PageHeader from '../components/PageHeader.vue'
import { useUiStore } from '../stores/ui'

const { t, locale } = useI18n()
const ui = useUiStore()
const origin = window.location.origin
const field = ref<HTMLTextAreaElement>()
const promptText = computed(() =>
  (locale.value === 'zh-CN' ? chinese : english).replace('http://127.0.0.1:6868', origin),
)

async function copyPrompt(): Promise<void> {
  const input = field.value
  if (!input) return
  const copied = () => ui.pushToast({ kind: 'success', key: 'aiPrompt.copied' })
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(input.value)
      copied()
      return
    } catch {
      // Browser permissions can block the asynchronous clipboard API.
    }
  }

  // On LAN HTTP, stay within the original click event for legacy copy.
  input.focus({ preventScroll: true })
  input.select()
  input.setSelectionRange(0, input.value.length)
  try {
    if (document.execCommand('copy')) {
      copied()
      return
    }
  } catch {
    // Keep the text selected for the browser's native copy action.
  }
  ui.pushToast({ kind: 'info', key: 'aiPrompt.selected' })
}
</script>

<template>
  <section>
    <PageHeader :title="t('nav.aiPrompt')" :subtitle="t('aiPrompt.subtitle')" />
    <div class="card prompt">
      <div class="prompt__header">
        <div>
          <div class="field__label">{{ t('aiPrompt.address') }}</div>
          <div class="mono">{{ origin }}</div>
        </div>
        <AppButton @click="copyPrompt">
          <IconCopy />
          {{ t('aiPrompt.copy') }}
        </AppButton>
      </div>
      <textarea
        ref="field"
        class="textarea"
        :aria-label="t('nav.aiPrompt')"
        :value="promptText"
        readonly
        spellcheck="false"
      />
      <p class="field__hint">{{ t('aiPrompt.hint') }}</p>
    </div>
  </section>
</template>

<style scoped>
.prompt {
  padding: var(--space-5);
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-3);
}

.prompt__header {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-3);
  overflow-wrap: anywhere;
}

.textarea {
  height: clamp(18rem, 55vh, 44rem);
  line-height: 1.65;
  padding: var(--space-4);
  background: var(--surface-secondary);
}
</style>
