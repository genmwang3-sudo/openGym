// Client-side image preparation for AI Coach chat attachments.
//
// Full-resolution images stay out of S.coach (which is capped at NAMESPACE_MAX = 256 KB and
// synced). We resize to <=1280px JPEG for the multimodal API request and keep a tiny <=200px
// JPEG thumbnail for display inside the chat bubble.

export const MAX_COACH_IMAGES = 3
const API_MAX_DIM = 1280
const API_QUALITY = 0.82
const THUMB_MAX_DIM = 200
const THUMB_QUALITY = 0.65
const IMAGE_EXT_RE = /\.(jpe?g|png|webp|gif|heic|heif)$/i

function readAsDataUrl(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result || ''))
    reader.onerror = () => reject(reader.error || new Error('could not read image'))
    reader.readAsDataURL(file)
  })
}

function loadImage(src) {
  return new Promise((resolve, reject) => {
    const img = new Image()
    img.onload = () => resolve(img)
    img.onerror = () => reject(new Error('could not decode image'))
    img.src = src
  })
}

function resizeToJpeg(img, maxDim, quality) {
  const w = img.naturalWidth || img.width || 0
  const h = img.naturalHeight || img.height || 0
  if (!w || !h) return null
  const scale = Math.min(1, maxDim / Math.max(w, h))
  const tw = Math.max(1, Math.round(w * scale))
  const th = Math.max(1, Math.round(h * scale))
  const canvas = document.createElement('canvas')
  canvas.width = tw
  canvas.height = th
  const ctx = canvas.getContext && canvas.getContext('2d')
  if (!ctx) return null
  ctx.drawImage(img, 0, 0, tw, th)
  return canvas.toDataURL('image/jpeg', quality)
}

function splitDataUrl(dataUrl) {
  const m = /^data:(image\/(?:jpeg|png|webp|gif));base64,(.+)$/i.exec(String(dataUrl || ''))
  if (!m) return null
  return { mime: m[1].toLowerCase(), base64: m[2] }
}

export async function prepareCoachImage(file) {
  const isImg = /^image\//i.test(file?.type || '') || IMAGE_EXT_RE.test(file?.name || '')
  if (!file || !isImg) throw new Error('unsupported image file')
  const rawUrl = await readAsDataUrl(file)
  let apiUrl = rawUrl
  let thumb = rawUrl
  try {
    if (typeof Image !== 'undefined' && typeof document !== 'undefined') {
      const img = await loadImage(rawUrl)
      const resized = resizeToJpeg(img, API_MAX_DIM, API_QUALITY)
      const small = resizeToJpeg(img, THUMB_MAX_DIM, THUMB_QUALITY)
      if (resized) apiUrl = resized
      if (small) thumb = small
    }
  } catch {
    // Fallback to raw data URL when canvas/Image decoding is unavailable (e.g. JSDOM tests).
  }
  const parsed = splitDataUrl(apiUrl)
  if (!parsed) throw new Error('unsupported image format')
  const id = 'img-' + Math.random().toString(36).slice(2, 10)
  return { id, mime: parsed.mime, base64: parsed.base64, dataUrl: apiUrl, thumb }
}

export function toApiImages(list) {
  if (!Array.isArray(list) || !list.length) return null
  return list.slice(0, MAX_COACH_IMAGES).map(({ mime, base64, dataUrl }) => ({ mime, base64, dataUrl }))
}
