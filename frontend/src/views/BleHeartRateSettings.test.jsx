// @vitest-environment happy-dom
import React, { act } from 'react'
import { createRoot } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

globalThis.IS_REACT_ACT_ENVIRONMENT = true

const mocks = vi.hoisted(() => ({ toast: vi.fn(), openSheet: vi.fn() }))
vi.mock('../store/useUI.js', () => {
  const useUI = selector => (selector ? selector({ toast: mocks.toast, openSheet: mocks.openSheet }) : { toast: mocks.toast, openSheet: mocks.openSheet })
  useUI.getState = () => ({ toast: mocks.toast, openSheet: mocks.openSheet })
  return { useUI }
})

import BleHeartRateSettingsPage from './BleHeartRateSettings.jsx'
import { readBleHrPrefs } from '../lib/ble-hr.ts'
import { PAGES, WATCH_PAGES, pageVisible } from './settings-pages.js'

let host, root
beforeEach(() => {
  localStorage.clear()
  mocks.toast.mockClear()
  host = document.createElement('div')
  document.body.appendChild(host)
  root = createRoot(host)
})
afterEach(() => {
  act(() => root.unmount())
  host.remove()
})

function makeApi(over = {}) {
  const listeners = {}
  return {
    listeners,
    status: vi.fn(async () => ({ supported: true, enabled: true, permissionsGranted: true, scanning: false, state: 'disconnected', running: false, wid: '' })),
    requestPermissions: vi.fn(async () => true),
    startScan: vi.fn(async () => true),
    stopScan: vi.fn(async () => {}),
    connect: vi.fn(async () => ({ ok: true })),
    disconnect: vi.fn(async () => true),
    addListener: vi.fn(async (name, fn) => { listeners[name] = fn; return { remove: () => {} } }),
    notifyWatch: vi.fn(async () => true),
    diagnostics: vi.fn(async () => ({ notificationsEnabled: true, exactAlarmsAllowed: false, ignoringBatteryOptimizations: false, sdkInt: 34 })),
    openSystemSettings: vi.fn(async () => true),
    ...over,
  }
}

const flush = async () => { await act(async () => { await Promise.resolve(); await Promise.resolve() }) }
const row = title => [...host.querySelectorAll('.lrow')].find(r => r.querySelector('.lrow-t')?.textContent === title)

describe('Settings → Watches → Bluetooth heart rate', () => {
  it('persists switches and sends a test watch alert', async () => {
    const api = makeApi()
    await act(async () => { root.render(<BleHeartRateSettingsPage api={api} />) })
    await flush()

    await act(async () => { row('Use during workouts').querySelector('[role="switch"]').click() })
    expect(readBleHrPrefs().enabled).toBe(true)

    await act(async () => { row('Rest alerts on watch').querySelector('[role="switch"]').click() })
    expect(readBleHrPrefs().watchNotice).toBe(false)

    await act(async () => { row('Test watch alert').click() })
    expect(api.notifyWatch).toHaveBeenCalledWith({
      title: 'Rest’s over. Next set!',
      body: 'Up next: Bench Press · 80 kg × 8',
      vibrate: true,
    })
    expect(mocks.toast).toHaveBeenCalledWith('Sent test alert to watch')
  })

  it('scans, sorts HR sensors first, and connects on tap', async () => {
    const api = makeApi()
    await act(async () => { root.render(<BleHeartRateSettingsPage api={api} />) })
    await flush()

    const scanBtn = [...host.querySelectorAll('button')].find(b => b.textContent.trim() === 'Scan for sensors')
    await act(async () => { scanBtn.click() })
    expect(api.requestPermissions).toHaveBeenCalled()
    expect(api.startScan).toHaveBeenCalledWith({ timeoutMs: 15000, allDevices: true })

    await act(async () => {
      api.listeners.scanResult({ address: '11:22', name: 'Other BLE', rssi: -45, hasHrService: false })
      api.listeners.scanResult({ address: 'AA:BB', name: 'HONOR Watch Fit 6', rssi: -68, hasHrService: true })
    })
    const fitRow = row('HONOR Watch Fit 6')
    expect(fitRow).toBeTruthy()
    expect(fitRow.textContent).toContain('Heart rate sensor')

    await act(async () => { fitRow.click() })
    expect(api.connect).toHaveBeenCalledWith({ address: 'AA:BB', name: 'HONOR Watch Fit 6' })
    expect(readBleHrPrefs()).toMatchObject({ address: 'AA:BB', name: 'HONOR Watch Fit 6', enabled: true })
  })

  it('shows Android alert reliability diagnostics and opens system settings on tap', async () => {
    const api = makeApi()
    await act(async () => { root.render(<BleHeartRateSettingsPage api={api} />) })
    await flush()

    expect(row('Notifications').textContent).toContain('OK')
    expect(row('Exact alarms').textContent).toContain('Restricted')
    expect(row('Background battery').textContent).toContain('Optimized')

    await act(async () => { row('Exact alarms').click() })
    expect(api.openSystemSettings).toHaveBeenCalledWith('exactAlarm')
    await act(async () => { row('Background battery').click() })
    expect(api.openSystemSettings).toHaveBeenCalledWith('battery')
    expect(row('HR recovery alert').textContent).toContain('Off')
  })

  it('is visible on Android mobile only, under Watches', () => {
    const ctx = over => ({ mobile: true, android: true, ios: false, demo: false, mod: () => true, ...over })
    expect(PAGES['ble-hr'].parent).toBe('watches')
    expect(WATCH_PAGES).toContain('ble-hr')
    expect(pageVisible('ble-hr', ctx())).toBe(true)
    expect(pageVisible('ble-hr', ctx({ android: false, ios: true }))).toBe(false)
    expect(pageVisible('ble-hr', ctx({ mobile: false, android: false }))).toBe(false)
    expect(pageVisible('ble-hr', ctx({ demo: true }))).toBe(false)
    expect(pageVisible('ble-hr', ctx({ mod: id => id !== 'watch' }))).toBe(false)
  })
})
