// Android BLE heart-rate sensor bridge (BleHeartRatePlugin.java), feeding phone-workout.js
// and Settings -> Watches -> Bluetooth heart rate.
import { MOBILE, nativePlatform } from './mobile.js'

export const BLE_HR_PREFS_KEY = 'gym_ble_hr_prefs'

export interface BleHrPrefs {
  enabled: boolean
  address: string
  name: string
  watchNotice: boolean
  watchHeadsUpSec: 0 | 10 | 15
  hrRecoveryBpm: 0 | 110 | 120 | 130
}

export interface BleDeviceInfo {
  address: string
  name: string
}

export interface BleScanDevice extends BleDeviceInfo {
  rssi: number
  hasHrService: boolean
}

export interface BleHrStatus {
  supported: boolean
  enabled: boolean
  permissionsGranted: boolean
  scanning: boolean
  state: 'disconnected' | 'connecting' | 'connected' | 'ready'
  device?: BleDeviceInfo
  savedDevice?: BleDeviceInfo
  latest?: { at: number; bpm: number }
  running: boolean
  wid: string
  sessionStart?: number
}

export interface BleHrNativePlugin {
  status(): Promise<BleHrStatus>
  requestPermissions(): Promise<{ granted: boolean }>
  startScan(opts?: { timeoutMs?: number; allDevices?: boolean }): Promise<{ scanning: boolean }>
  stopScan(): Promise<{ scanning: boolean }>
  connect(opts: { address: string; name?: string }): Promise<{ ok: boolean; state?: string; device?: BleDeviceInfo }>
  disconnect(opts?: { forget?: boolean }): Promise<{ ok: boolean }>
  startSession(opts: { wid: string; address?: string; name?: string }): Promise<{ ok: boolean; start: number }>
  endSession(opts: { wid?: string; keepConnected?: boolean }): Promise<{ ok: boolean }>
  samples(opts?: { since?: number }): Promise<{ samples: Array<[number, number]> }>
  clearSamples(): Promise<{ ok: boolean }>
  addListener(event: string, cb: (ev: Record<string, unknown>) => void): Promise<{ remove?: () => void }> | { remove?: () => void }
}

const DEFAULT_PREFS: BleHrPrefs = {
  enabled: false,
  address: '',
  name: '',
  watchNotice: true,
  watchHeadsUpSec: 0,
  hrRecoveryBpm: 0,
}

const prefListeners = new Set<(prefs: BleHrPrefs) => void>()

function sanitizePrefs(raw: unknown): BleHrPrefs {
  const obj = raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : {}
  const hu = Number(obj.watchHeadsUpSec)
  const hr = Number(obj.hrRecoveryBpm)
  return {
    enabled: obj.enabled === true,
    address: typeof obj.address === 'string' ? obj.address.trim() : '',
    name: typeof obj.name === 'string' ? obj.name.trim() : '',
    watchNotice: obj.watchNotice !== false,
    watchHeadsUpSec: hu === 10 || hu === 15 ? hu : 0,
    hrRecoveryBpm: hr === 110 || hr === 120 || hr === 130 ? hr : 0,
  }
}

export function readBleHrPrefs(): BleHrPrefs {
  try {
    const raw = localStorage.getItem(BLE_HR_PREFS_KEY)
    return raw ? sanitizePrefs(JSON.parse(raw)) : { ...DEFAULT_PREFS }
  } catch {
    return { ...DEFAULT_PREFS }
  }
}

export function writeBleHrPrefs(patch: Partial<BleHrPrefs>): BleHrPrefs {
  const next = sanitizePrefs({ ...readBleHrPrefs(), ...patch })
  try {
    localStorage.setItem(BLE_HR_PREFS_KEY, JSON.stringify(next))
  } catch {
    /* keep in-memory state moving even if storage is unavailable */
  }
  for (const fn of prefListeners) {
    try { fn(next) } catch { /* ignore listener errors */ }
  }
  return next
}

export function onBleHrPrefs(fn: (prefs: BleHrPrefs) => void): () => void {
  prefListeners.add(fn)
  return () => { prefListeners.delete(fn) }
}

export function formatBleDeviceName(device: unknown): string {
  if (typeof device === 'string') return device.trim()
  if (device && typeof device === 'object') {
    const d = device as { name?: unknown; address?: unknown }
    const name = typeof d.name === 'string' ? d.name.trim() : ''
    if (name) return name
    const addr = typeof d.address === 'string' ? d.address.trim() : ''
    if (addr) return addr
  }
  return ''
}

export function sortScanDevices(list: BleScanDevice[]): BleScanDevice[] {
  const byAddr = new Map<string, BleScanDevice>()
  for (const item of list || []) {
    if (!item || typeof item.address !== 'string' || !item.address.trim()) continue
    const address = item.address.trim()
    const normalized: BleScanDevice = {
      address,
      name: typeof item.name === 'string' ? item.name.trim() : '',
      rssi: Number.isFinite(Number(item.rssi)) ? Number(item.rssi) : -127,
      hasHrService: !!item.hasHrService,
    }
    const prev = byAddr.get(address)
    if (!prev) {
      byAddr.set(address, normalized)
      continue
    }
    byAddr.set(address, {
      address,
      name: normalized.name || prev.name,
      rssi: normalized.rssi > prev.rssi ? normalized.rssi : prev.rssi,
      hasHrService: prev.hasHrService || normalized.hasHrService,
    })
  }
  return [...byAddr.values()].sort((a, b) => {
    if (a.hasHrService !== b.hasHrService) return a.hasHrService ? -1 : 1
    if (a.rssi !== b.rssi) return b.rssi - a.rssi
    return (a.name || a.address).localeCompare(b.name || b.address)
  })
}

let pluginP: Promise<{ BLE: BleHrNativePlugin } | null> | null = null

const blePlugin = () => pluginP || (pluginP = (async () => {
  if (!MOBILE || (await nativePlatform()) !== 'android') return null
  const { registerPlugin } = await import('@capacitor/core')
  return { BLE: registerPlugin<BleHrNativePlugin>('BleHeartRate') }
})().catch(() => null))

export function _setBleHrPluginForTest(plugin: BleHrNativePlugin | null): void {
  pluginP = Promise.resolve(plugin ? { BLE: plugin } : null)
}

export async function bleHrStatus(): Promise<BleHrStatus | null> {
  try {
    const p = await blePlugin()
    return p ? await p.BLE.status() : null
  } catch {
    return null
  }
}

export async function bleHrRequestPermissions(): Promise<boolean> {
  try {
    const p = await blePlugin()
    if (!p) return false
    const r = await p.BLE.requestPermissions()
    return !!r?.granted
  } catch {
    return false
  }
}

export async function bleHrStartScan(opts: { timeoutMs?: number; allDevices?: boolean } = {}): Promise<boolean> {
  const p = await blePlugin()
  if (!p) return false
  const r = await p.BLE.startScan(opts)
  return !!r?.scanning
}

export async function bleHrStopScan(): Promise<void> {
  try {
    const p = await blePlugin()
    if (p) await p.BLE.stopScan()
  } catch { /* ignore */ }
}

export async function bleHrConnect(opts: { address: string; name?: string }): Promise<{ ok: boolean; state?: string; device?: BleDeviceInfo }> {
  const p = await blePlugin()
  if (!p) return { ok: false }
  return await p.BLE.connect(opts)
}

export async function bleHrDisconnect(opts: { forget?: boolean } = {}): Promise<boolean> {
  try {
    const p = await blePlugin()
    if (!p) return false
    const r = await p.BLE.disconnect(opts)
    return !!r?.ok
  } catch {
    return false
  }
}

export async function bleHrStartSession(opts: { wid: string; address?: string; name?: string }): Promise<{ ok: boolean; start: number }> {
  try {
    const p = await blePlugin()
    if (!p) return { ok: false, start: 0 }
    return await p.BLE.startSession(opts)
  } catch {
    return { ok: false, start: 0 }
  }
}

export async function bleHrEndSession(opts: { wid?: string; keepConnected?: boolean } = {}): Promise<boolean> {
  try {
    const p = await blePlugin()
    if (!p) return false
    const r = await p.BLE.endSession(opts)
    return !!r?.ok
  } catch {
    return false
  }
}

export async function bleHrSamples(since = 0): Promise<Array<[number, number]>> {
  try {
    const p = await blePlugin()
    if (!p) return []
    const r = await p.BLE.samples({ since })
    return Array.isArray(r?.samples) ? r.samples : []
  } catch {
    return []
  }
}

export async function bleHrClearSamples(): Promise<void> {
  try {
    const p = await blePlugin()
    if (p) await p.BLE.clearSamples()
  } catch { /* ignore */ }
}

export async function bleHrAddListener(event: string, cb: (ev: Record<string, unknown>) => void): Promise<{ remove: () => void }> {
  try {
    const p = await blePlugin()
    if (!p) return { remove: () => {} }
    const handle = await Promise.resolve(p.BLE.addListener(event, cb))
    return { remove: () => { try { handle?.remove?.() } catch { /* ignore */ } } }
  } catch {
    return { remove: () => {} }
  }
}

/**
 * Adapts BleHeartRatePlugin to the PhoneWorkout interface expected by phone-workout.js.
 */
export function createBleWorkoutAdapter() {
  return {
    async status() {
      const st = await bleHrStatus()
      return { supported: !!st?.supported, running: !!st?.running }
    },
    async recover() {
      const st = await bleHrStatus()
      if (st?.running && st?.wid) {
        return {
          wid: st.wid,
          start: Number(st.sessionStart) || Number(st.latest?.at) || Date.now(),
        }
      }
      return {}
    },
    async start({ wid }: { wid: string }) {
      const prefs = readBleHrPrefs()
      if (!prefs.enabled || !prefs.address) return { ok: false, start: 0 }
      return await bleHrStartSession({ wid, address: prefs.address, name: prefs.name })
    },
    async samples({ since }: { since?: number } = {}) {
      return { samples: await bleHrSamples(since || 0) }
    },
    async end({ wid }: { wid?: string } = {}) {
      await bleHrEndSession({ wid, keepConnected: false })
      return { ok: true }
    },
    async deadline() {
      /* Android BLE foreground service handles its own session lifecycle */
    },
    async addListener(name: string, fn: (ev: { bpm: number; at: number; device: string }) => void) {
      if (name !== 'heartRate') return { remove: () => {} }
      return await bleHrAddListener('heartRate', ev => {
        const bpm = Math.round(Number(ev?.bpm))
        const at = Number(ev?.at) || Date.now()
        const device = formatBleDeviceName(ev?.device)
        fn({ bpm, at, device })
      })
    },
  }
}
