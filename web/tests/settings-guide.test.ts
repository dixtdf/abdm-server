import { mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import SettingsPage from '../src/pages/SettingsPage.vue'
import { i18n } from '../src/i18n'
import { useSettingsStore } from '../src/stores/settings'
import { STORAGE_KEYS } from '../src/utils/storage'

afterEach(() => {
  vi.unstubAllGlobals()
  localStorage.clear()
  history.replaceState(null, '', '/')
})

it.each([true, false])('shares the origin without credentials (clipboard %s)', async available => {
  const writeText = vi.fn()
  vi.stubGlobal('navigator', { clipboard: available ? { writeText } : undefined })
  history.replaceState(null, '', '/settings?token=query-secret#private')
  localStorage.setItem(STORAGE_KEYS.token, 'stored-secret')
  const pinia = createPinia()
  useSettingsStore(pinia).loaded = true
  const wrapper = mount(SettingsPage, { attachTo: document.body, global: { plugins: [pinia, i18n] } })
  const field = wrapper.get('textarea').element as HTMLTextAreaElement
  expect(field.value).toContain(JSON.stringify({ location: window.location.origin }))
  expect(field.value).not.toMatch(/secret|#private/)
  expect(field.value).toContain('POST {location}/api/v1/downloads')
  await wrapper.get('textarea + button').trigger('click')
  if (available) {
    expect(writeText).toHaveBeenCalledWith(field.value)
  } else {
    expect(field.selectionEnd - field.selectionStart).toBe(field.value.length)
  }
  wrapper.unmount()
})
