import { mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import AiPromptPage from '../src/pages/AiPromptPage.vue'
import { applyLocale, i18n } from '../src/i18n'
import { useUiStore } from '../src/stores/ui'
import { STORAGE_KEYS } from '../src/utils/storage'

afterEach(() => {
  vi.unstubAllGlobals()
  localStorage.removeItem(STORAGE_KEYS.token)
  history.replaceState(null, '', '/')
  applyLocale('system')
  Reflect.deleteProperty(document, 'execCommand')
})

function setup() {
  const pinia = createPinia()
  const wrapper = mount(AiPromptPage, { attachTo: document.body, global: { plugins: [pinia, i18n] } })
  const field = wrapper.get('textarea').element as HTMLTextAreaElement
  const copy = () => wrapper.get('.prompt button').trigger('click')
  return { wrapper, field, copy, ui: useUiStore(pinia) }
}

it('copies the current language and origin without credentials', async () => {
  const writeText = vi.fn()
  vi.stubGlobal('navigator', { clipboard: { writeText } })
  history.replaceState(null, '', '/ai-prompt?token=query-secret#private')
  localStorage.setItem(STORAGE_KEYS.token, 'stored-secret')
  const { wrapper, field, copy } = setup()
  for (const language of ['zh-CN', 'en-US'] as const) {
    applyLocale(language)
    await nextTick()
    expect(field.value).toContain(language === 'zh-CN' ? '下载文件' : 'Download a file')
    expect(field.value).toContain(JSON.stringify({ location: window.location.origin }))
    expect(field.value).not.toMatch(/secret|#private/)
    expect(field.value).toContain('POST {location}/api/v1/downloads')
    await copy()
    expect(writeText).toHaveBeenLastCalledWith(field.value)
  }
  wrapper.unmount()
})

it.each(['http', 'denied', 'unsupported'])('handles clipboard mode %s', async mode => {
  const clipboard = mode === 'denied' ? { writeText: vi.fn().mockRejectedValue(new Error()) } : undefined
  vi.stubGlobal('navigator', { clipboard })
  const { wrapper, field, copy, ui } = setup()
  const exec = vi.fn(() => {
    expect(field.selectionEnd - field.selectionStart).toBe(field.value.length)
    return mode !== 'unsupported'
  })
  document.execCommand = exec
  await copy()
  expect(exec).toHaveBeenCalledWith('copy')
  expect(ui.toasts.at(-1)?.key).toBe(mode === 'unsupported' ? 'aiPrompt.selected' : 'aiPrompt.copied')
  wrapper.unmount()
})
