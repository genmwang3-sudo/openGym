// Settings → Watches → Bluetooth heart rate (Android): pair an Honor Watch Fit 6 or BLE HR strap
// over standard Heart Rate Service (0x180D) and test watch rest notifications.
import { useEffect, useState } from 'react'
import { t } from '../lib/i18n.js'
import { useUI } from '../store/useUI.js'
import { Section, Row, Switch, SelectRow, Button } from '../components/ui.jsx'
import { notifyWatchNative, restAlertDiagnostics, openRestSystemSettings } from '../lib/rest-alert.js'
import {
  bleHrStatus,
  bleHrRequestPermissions,
  bleHrStartScan,
  bleHrStopScan,
  bleHrConnect,
  bleHrDisconnect,
  bleHrAddListener,
  readBleHrPrefs,
  writeBleHrPrefs,
  onBleHrPrefs,
  formatBleDeviceName,
  sortScanDevices,
} from '../lib/ble-hr.ts'

const defaultApi = {
  status: bleHrStatus,
  requestPermissions: bleHrRequestPermissions,
  startScan: bleHrStartScan,
  stopScan: bleHrStopScan,
  connect: bleHrConnect,
  disconnect: bleHrDisconnect,
  addListener: bleHrAddListener,
  notifyWatch: notifyWatchNative,
  diagnostics: restAlertDiagnostics,
  openSystemSettings: openRestSystemSettings,
}

function stateLabel(state, bpm) {
  if (bpm) return t('{0} bpm', bpm)
  switch (state) {
    case 'ready': return t('Connected')
    case 'connected': return t('Connected')
    case 'connecting': return t('Connecting…')
    default: return t('Disconnected')
  }
}

/** `api`: native BLE calls (tests pass their own mock). */
export default function BleHeartRateSettingsPage({ api = defaultApi }) {
  const toast = useUI(s => s.toast)
  const [prefs, setPrefs] = useState(readBleHrPrefs)
  const [status, setStatus] = useState(null)
  const [scanning, setScanning] = useState(false)
  const [devices, setDevices] = useState([])
  const [liveBpm, setLiveBpm] = useState(null)
  const [busy, setBusy] = useState(false)
  const [diag, setDiag] = useState(null)

  useEffect(() => onBleHrPrefs(() => setPrefs(readBleHrPrefs())), [])

  useEffect(() => {
    let gone = false
    const loadDiag = () => api.diagnostics?.().then(res => { if (!gone && res) setDiag(res) }).catch(() => {})
    loadDiag()
    const onVis = () => { if (document.visibilityState === 'visible') loadDiag() }
    document.addEventListener('visibilitychange', onVis)
    return () => { gone = true; document.removeEventListener('visibilitychange', onVis) }
  }, [api])

  useEffect(() => {
    let gone = false
    const subs = []
    const refresh = () => api.status().then(st => {
      if (gone || !st) return
      setStatus(st)
      setScanning(!!st.scanning)
      if (st.latest?.bpm && Date.now() - Number(st.latest.at || 0) < 60_000) setLiveBpm(st.latest.bpm)
    }).catch(() => {})

    refresh()
    Promise.resolve(api.addListener('scanResult', ev => {
      if (gone || !ev?.address) return
      setDevices(prev => sortScanDevices([...prev, {
        address: String(ev.address),
        name: String(ev.name || ''),
        rssi: Number(ev.rssi ?? -127),
        hasHrService: !!ev.hasHrService,
      }]))
    })).then(h => { if (gone) h?.remove?.(); else subs.push(h) }).catch(() => {})

    Promise.resolve(api.addListener('heartRate', ev => {
      const bpm = Math.round(Number(ev?.bpm))
      if (!gone && bpm >= 25 && bpm <= 250) setLiveBpm(bpm)
    })).then(h => { if (gone) h?.remove?.(); else subs.push(h) }).catch(() => {})

    Promise.resolve(api.addListener('connectionState', ev => {
      if (gone) return
      if (ev?.state === 'disconnected') setLiveBpm(null)
      refresh()
    })).then(h => { if (gone) h?.remove?.(); else subs.push(h) }).catch(() => {})

    return () => {
      gone = true
      subs.forEach(s => s?.remove?.())
      api.stopScan?.().catch(() => {})
    }
  }, [api])

  const set = patch => setPrefs(writeBleHrPrefs(patch))

  const startScan = async () => {
    if (scanning) {
      await api.stopScan?.().catch(() => {})
      setScanning(false)
      return
    }
    setBusy(true)
    try {
      const granted = await api.requestPermissions()
      if (!granted) {
        toast?.(t('Bluetooth permission is needed to scan for sensors.'))
        return
      }
      setDevices([])
      const ok = await api.startScan({ timeoutMs: 15000, allDevices: true })
      setScanning(!!ok)
    } catch {
      toast?.(t('Could not start Bluetooth scan. Turn Bluetooth on and try again.'))
      setScanning(false)
    } finally {
      setBusy(false)
    }
  }

  const pickDevice = async d => {
    setBusy(true)
    try {
      await api.stopScan?.().catch(() => {})
      setScanning(false)
      const name = formatBleDeviceName(d)
      writeBleHrPrefs({ address: d.address, name, enabled: true })
      await api.connect({ address: d.address, name })
      const st = await api.status().catch(() => null)
      if (st) setStatus(st)
      toast?.(t('Connected to {0}', name))
    } catch {
      toast?.(t('Saved {0}. Turn on heart rate broadcast on your watch when you start.', formatBleDeviceName(d)))
    } finally {
      setBusy(false)
    }
  }

  const toggleConnect = async () => {
    if (!prefs.address) return
    setBusy(true)
    try {
      if (status?.state === 'ready' || status?.state === 'connected' || status?.state === 'connecting') {
        await api.disconnect({ forget: false })
        setLiveBpm(null)
      } else {
        await api.connect({ address: prefs.address, name: prefs.name })
      }
      const st = await api.status().catch(() => null)
      if (st) setStatus(st)
    } catch {
      toast?.(t('Could not reach {0}. Make sure heart rate broadcast is on.', prefs.name || prefs.address))
    } finally {
      setBusy(false)
    }
  }

  const forgetDevice = async () => {
    setBusy(true)
    try {
      await api.disconnect({ forget: true })
      setLiveBpm(null)
      writeBleHrPrefs({ address: '', name: '', enabled: false })
      const st = await api.status().catch(() => null)
      if (st) setStatus(st)
    } finally {
      setBusy(false)
    }
  }

  const testWatch = async () => {
    const shown = await api.notifyWatch({
      title: t('Rest’s over. Next set!'),
      body: t('Up next: Bench Press · 80 kg × 8'),
      vibrate: true,
    })
    toast?.(shown ? t('Sent test alert to watch') : t('Notifications are off for openGym.'))
  }

  const savedLabel = formatBleDeviceName({ address: prefs.address, name: prefs.name })
  const connState = status?.state || 'disconnected'
  const isActiveConn = connState === 'ready' || connState === 'connected' || connState === 'connecting'

  const headsUpOptions = [
    { value: 0, label: t('Off') },
    { value: 10, label: t('10 s') },
    { value: 15, label: t('15 s') },
  ]
  const recoveryOptions = [
    { value: 0, label: t('Off') },
    { value: 110, label: t('≤ 110 bpm') },
    { value: 120, label: t('≤ 120 bpm') },
    { value: 130, label: t('≤ 130 bpm') },
  ]
  const openSys = target => api.openSystemSettings?.(target).catch(() => {})

  return <>
    <Section title={t('Watch alerts')} footer={t('Works via watch notifications — heart rate broadcast is not required.')}>
      <Row icon="bell" iconTint="var(--orange)" title={t('Rest alerts on watch')}
        subtitle={t('Sends the next exercise and target to your watch when a rest ends.')}>
        <Switch checked={prefs.watchNotice} onChange={v => set({ watchNotice: v })} aria-label={t('Rest alerts on watch')} />
      </Row>
      {prefs.watchNotice && (
        <SelectRow icon="clock" iconTint="var(--purple)" title={t('Heads-up alert')}
          value={prefs.watchHeadsUpSec}
          options={headsUpOptions}
          onChange={v => set({ watchHeadsUpSec: v })} />
      )}
      <Row icon="bolt" iconTint="var(--blue)" title={t('Test watch alert')} accessory="chevron" onClick={testWatch} />
    </Section>

    {diag && <Section title={t('Alert reliability')}>
      <Row icon="bell" iconTint={diag.notificationsEnabled ? 'var(--green)' : 'var(--yellow)'}
        title={t('Notifications')}
        value={diag.notificationsEnabled ? t('OK') : t('Off — tap to enable')}
        accessory="chevron"
        onClick={() => openSys('notifications')} />
      <Row icon="clock" iconTint={diag.exactAlarmsAllowed ? 'var(--green)' : 'var(--yellow)'}
        title={t('Exact alarms')}
        value={diag.exactAlarmsAllowed ? t('OK') : t('Restricted — tap to allow')}
        accessory="chevron"
        onClick={() => openSys('exactAlarm')} />
      <Row icon="bolt" iconTint={diag.ignoringBatteryOptimizations ? 'var(--green)' : 'var(--yellow)'}
        title={t('Background battery')}
        value={diag.ignoringBatteryOptimizations ? t('Unrestricted') : t('Optimized — tap to allow')}
        accessory="chevron"
        onClick={() => openSys('battery')} />
    </Section>}

    <Section title={t('Bluetooth heart rate')} footer={t('Optional. Turn on heart rate broadcast on your watch to record live heart rate.')}>
      <Row icon="heart" iconTint="var(--red)" title={t('Use during workouts')}>
        <Switch checked={prefs.enabled} onChange={v => set({ enabled: v })} aria-label={t('Use during workouts')} />
      </Row>
      <SelectRow icon="heart" iconTint="var(--orange)" title={t('HR recovery alert')}
        value={prefs.hrRecoveryBpm}
        options={recoveryOptions}
        onChange={v => set({ hrRecoveryBpm: v })} />
    </Section>

    {prefs.address && <Section title={t('Saved sensor')}>
      <Row icon="watch" iconTint={connState === 'ready' || connState === 'connected' ? 'var(--green)' : 'var(--grey)'}
        title={savedLabel} subtitle={stateLabel(connState, liveBpm)} />
      <div className="intg-btns">
        <Button variant="tinted" disabled={busy} onClick={toggleConnect}>
          {isActiveConn ? t('Disconnect') : t('Connect')}
        </Button>
        <Button variant="plain" disabled={busy} onClick={forgetDevice}>{t('Forget device')}</Button>
      </div>
    </Section>}

    <Section title={t('Nearby sensors')}>
      <div className="intg-btns">
        <Button variant="primary" disabled={busy} onClick={startScan}>
          {scanning ? t('Stop scan') : t('Scan for sensors')}
        </Button>
      </div>
      {devices.map(d => (
        <Row key={d.address} icon="heart" iconTint={d.hasHrService ? 'var(--red)' : 'var(--grey)'}
          title={formatBleDeviceName(d)}
          subtitle={d.hasHrService ? t('Heart rate sensor · {0} dBm', d.rssi) : `${d.address} · ${d.rssi} dBm`}
          accessory="chevron"
          onClick={() => pickDevice(d)} />
      ))}
    </Section>
  </>
}
