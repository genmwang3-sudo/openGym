// @vitest-environment happy-dom
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'

vi.mock('./mobile.js', () => ({
  MOBILE: true,
  nativePlatform: async () => 'android',
}))

import {
  BLE_HR_PREFS_KEY,
  readBleHrPrefs,
  writeBleHrPrefs,
  onBleHrPrefs,
  formatBleDeviceName,
  sortScanDevices,
  createBleWorkoutAdapter,
  _setBleHrPluginForTest,
} from './ble-hr.ts'
import { startPhoneWorkout, liveHeartRate, _setPhonePluginForTest } from './phone-workout.js'

const now = 1_800_000_000_000

function makeStore<T extends Record<string, unknown>>(initial: T) {
  let st = initial
  const subs = new Set<(next: T, prev: T) => void>()
  return {
    getState: () => st,
    setState: (patch: Partial<T>) => { const prev = st; st = { ...st, ...patch }; subs.forEach(fn => fn(st, prev)) },
    subscribe: (fn: (next: T, prev: T) => void) => { subs.add(fn); return () => { subs.delete(fn) } },
  }
}

const flush = async () => { for (let i = 0; i < 20; i++) await Promise.resolve() }

describe('ble-hr helpers and prefs', () => {
  beforeEach(() => { localStorage.clear() })

  it('reads defaults and persists updates with listener notifications', () => {
    expect(readBleHrPrefs()).toEqual({ enabled: false, address: '', name: '', watchNotice: true, watchHeadsUpSec: 0, hrRecoveryBpm: 0 })
    const events: Array<{ enabled: boolean }> = []
    const off = onBleHrPrefs(p => events.push({ enabled: p.enabled }))
    const updated = writeBleHrPrefs({ enabled: true, address: 'AA:BB:CC:11:22:33', name: 'HONOR Watch Fit 6', watchHeadsUpSec: 15, hrRecoveryBpm: 120 })
    expect(updated).toEqual({ enabled: true, address: 'AA:BB:CC:11:22:33', name: 'HONOR Watch Fit 6', watchNotice: true, watchHeadsUpSec: 15, hrRecoveryBpm: 120 })
    expect(writeBleHrPrefs({ watchHeadsUpSec: 7 as 0, hrRecoveryBpm: 99 as 0 })).toMatchObject({ watchHeadsUpSec: 0, hrRecoveryBpm: 0 })
    expect(JSON.parse(localStorage.getItem(BLE_HR_PREFS_KEY) || '{}')).toEqual({ ...updated, watchHeadsUpSec: 0, hrRecoveryBpm: 0 })
    expect(events).toEqual([{ enabled: true }, { enabled: true }])
    off()
  })

  it('formats device names and sorts HR-service devices before stronger RSSI', () => {
    expect(formatBleDeviceName('Fit 6')).toBe('Fit 6')
    expect(formatBleDeviceName({ address: '11:22', name: 'HONOR Watch Fit 6' })).toBe('HONOR Watch Fit 6')
    expect(formatBleDeviceName({ address: '11:22', name: '' })).toBe('11:22')
    const sorted = sortScanDevices([
      { address: 'AA', name: 'Speaker', rssi: -45, hasHrService: false },
      { address: 'BB', name: 'Fit 6', rssi: -70, hasHrService: true },
      { address: 'BB', name: 'Fit 6', rssi: -62, hasHrService: false },
      { address: 'CC', name: 'Polar H10', rssi: -55, hasHrService: true },
    ])
    expect(sorted.map(d => d.address)).toEqual(['CC', 'BB', 'AA'])
    expect(sorted[1]?.rssi).toBe(-62)
    expect(sorted[1]?.hasHrService).toBe(true)
  })
})

describe('BLE workout adapter with phone-workout', () => {
  afterEach(() => { vi.useRealTimers() })

  it('streams live HR and writes set.hr / set.restHr patches in Android BLE mode', async () => {
    localStorage.clear()
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(now)

    const listeners: Record<string, (ev: Record<string, unknown>) => void> = {}
    const bleMock = {
      status: vi.fn(async () => ({
        supported: true, enabled: true, permissionsGranted: true, scanning: false,
        state: 'ready' as const, running: false, wid: '', sessionStart: 0,
      })),
      requestPermissions: vi.fn(async () => ({ granted: true })),
      startScan: vi.fn(async () => ({ scanning: true })),
      stopScan: vi.fn(async () => ({ scanning: false })),
      connect: vi.fn(async () => ({ ok: true })),
      disconnect: vi.fn(async () => ({ ok: true })),
      startSession: vi.fn(async (_opts: { wid: string }) => ({ ok: true, start: now })),
      endSession: vi.fn(async () => ({ ok: true })),
      samples: vi.fn(async () => ({
        samples: [
          [now + 10_000, 132],
          [now + 20_000, 144],
          [now + 40_000, 148],
          [now + 75_000, 108],
          [now + 95_000, 102],
        ] as Array<[number, number]>,
      })),
      clearSamples: vi.fn(async () => ({ ok: true })),
      addListener: vi.fn((name: string, fn: (ev: Record<string, unknown>) => void) => {
        listeners[name] = fn
        return { remove: () => {} }
      }),
    }
    _setBleHrPluginForTest(bleMock)
    const adapter = createBleWorkoutAdapter()
    _setPhonePluginForTest(adapter, 'ble')

    writeBleHrPrefs({ enabled: true, address: 'AA:BB:CC:11:22:33', name: 'HONOR Watch Fit 6', watchNotice: true })

    const S = makeStore<{ ready: boolean; S: { active: Record<string, unknown> | null; workouts: Array<Record<string, unknown>> } }>({ ready: true, S: { active: null, workouts: [] } })
    const UI = makeStore<{ timer: Record<string, unknown> | null }>({ timer: null })
    const apply = vi.fn()
    const stop = await startPhoneWorkout({ useStore: S, useUI: UI, apply, watch: {} })
    await flush()

    S.setState({ S: { active: { id: 'w-ble', start: now, entries: [{ id: 'bench', sets: [{ w: 80, r: 8 }] }] }, workouts: [] } })
    await flush()
    expect(bleMock.startSession).toHaveBeenCalledWith({ wid: 'w-ble', address: 'AA:BB:CC:11:22:33', name: 'HONOR Watch Fit 6' })

    listeners.heartRate?.({ bpm: 138, at: now + 15_000, device: { address: 'AA:BB:CC:11:22:33', name: 'HONOR Watch Fit 6' } })
    expect(liveHeartRate(now + 15_000)).toEqual({ bpm: 138, at: now + 15_000, device: 'HONOR Watch Fit 6' })

    vi.setSystemTime(now + 60_000)
    S.setState({ S: { active: { id: 'w-ble', start: now, entries: [{ id: 'bench', sets: [{ w: 80, r: 8, done: true, at: now + 60_000 }] }] }, workouts: [] } })
    UI.setState({ timer: { left: 90, total: 90, endsAt: now + 150_000, forIdx: 0, forSet: 0 } })
    await vi.advanceTimersByTimeAsync(3500)
    await flush()

    expect(apply).toHaveBeenCalledTimes(1)
    expect(apply.mock.calls[0]?.[0]?.[0]).toMatchObject({
      where: { wid: 'w-ble', exId: 'bench', entryIdx: 0, setIdx: 0 },
      fields: { hr: { max: 148 } },
    })

    const finished = { id: 'w-ble', name: 'Push', start: now, end: now + 100_000, entries: [{ id: 'bench', sets: [{ w: 80, r: 8, done: true, at: now + 60_000 }] }] }
    S.setState({ S: { active: null, workouts: [finished] } })
    await flush()
    expect(bleMock.endSession).toHaveBeenCalledWith({ wid: 'w-ble', keepConnected: false })
    stop()
  })
})
