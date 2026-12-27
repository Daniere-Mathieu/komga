import { ApiBaseUrl } from '@/api/base'
import type { ApiErrorCause } from '@/api/komga-client'

export type UploadDestination = { libraryId: string } & (
  { seriesId: string; folder?: never } | { folder: string; seriesId?: never }
)

type UploadOptions = {
  onProgress?: (percent: number) => void
  signal?: AbortSignal
}

/**
 * Upload a book to a library.
 *
 * The generated client is not used because `fetch` cannot report the progress of an upload.
 */
export function uploadBook(
  file: File,
  { libraryId, seriesId, folder }: UploadDestination,
  { onProgress, signal }: UploadOptions = {},
): Promise<void> {
  const query = new URLSearchParams({ fileName: file.name })
  if (seriesId !== undefined) query.set('seriesId', seriesId)
  if (folder !== undefined) query.set('folder', folder)

  return new Promise((resolve, reject) => {
    const fail = (cause?: ApiErrorCause) => reject(new Error('upload failed', { cause }))
    const xhr = new XMLHttpRequest()
    xhr.open(
      'POST',
      `${ApiBaseUrl.noSlash}/api/v1/libraries/${encodeURIComponent(libraryId)}/books?${query}`,
    )
    // same settings as the generated client
    xhr.withCredentials = true
    xhr.setRequestHeader('X-Requested-With', 'XMLHttpRequest')
    xhr.setRequestHeader('Content-Type', 'application/octet-stream')

    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable && event.total > 0)
        onProgress?.(Math.floor((event.loaded / event.total) * 100))
    }
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300) {
        resolve()
        return
      }
      let body: { message?: string } | undefined
      try {
        body = JSON.parse(xhr.responseText)
      } catch {
        // the response may not come from Komga, for example if a reverse proxy limits the size of uploads
      }
      fail({ status: xhr.status, message: body?.message, body })
    }
    xhr.onerror = () => fail()
    xhr.onabort = () => fail()

    if (signal?.aborted) {
      fail()
      return
    }
    signal?.addEventListener('abort', () => xhr.abort(), { once: true })
    xhr.send(file)
  })
}
