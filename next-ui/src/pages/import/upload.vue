<template>
  <v-container
    fluid
    class="pa-0 pa-sm-4 h-100 h-sm-auto"
  >
    <v-row>
      <v-col cols="12">
        <v-btn-toggle
          v-model="destinationType"
          mandatory
          variant="outlined"
          divided
          :disabled="uploading"
        >
          <v-btn
            value="folder"
            :text="
              $formatMessage({
                description: 'Upload books view: destination, new series',
                defaultMessage: 'New series',
                id: 'br5JD9',
              })
            "
          />
          <v-btn
            value="series"
            :text="
              $formatMessage({
                description: 'Upload books view: destination, existing series',
                defaultMessage: 'Existing series',
                id: 'KdfsIU',
              })
            "
          />
        </v-btn-toggle>
      </v-col>

      <template v-if="destinationType === 'folder'">
        <v-col
          cols="12"
          sm="6"
        >
          <v-select
            v-model="libraryId"
            :items="libraries"
            item-title="name"
            item-value="id"
            hide-details="auto"
            :disabled="uploading"
            :label="
              $formatMessage({
                description: 'Upload books view: library field label',
                defaultMessage: 'Library',
                id: 'KRaqIG',
              })
            "
          />
        </v-col>
        <v-col
          cols="12"
          sm="6"
        >
          <v-text-field
            v-model="folder"
            hide-details="auto"
            persistent-hint
            :disabled="uploading"
            :hint="
              $formatMessage({
                description: 'Upload books view: folder field hint',
                defaultMessage: 'The folder is created in the library if it does not exist',
                id: 'fpfUOK',
              })
            "
            :label="
              $formatMessage({
                description: 'Upload books view: folder field label',
                defaultMessage: 'Series folder',
                id: 'durQsE',
              })
            "
          />
        </v-col>
      </template>

      <v-col
        v-else
        cols="12"
      >
        <v-btn
          id="upload-select-series"
          :disabled="uploading"
          :text="
            series?.metadata.title ??
            $formatMessage({
              description: 'Upload books view: select series button',
              defaultMessage: 'Select series',
              id: 'Njf3Ly',
            })
          "
        />
        <DialogSeriesPicker
          activator="#upload-select-series"
          :fullscreen="display.xs.value"
          :include-one-shots="false"
          @selected-series="(selected) => (series = selected)"
        />
      </v-col>
    </v-row>

    <v-file-upload
      :model-value="[]"
      class="my-4"
      multiple
      :filter-by-type="extensions.join(',')"
      :disabled="uploading"
      :title="
        $formatMessage({
          description: 'Upload books view: dropzone title',
          defaultMessage: 'Drag and drop books here',
          id: 'v3LnNn',
        })
      "
      @rejected="handleReject()"
      @update:model-value="(files) => addFiles(files)"
    />

    <template v-if="queue.length > 0">
      <v-list>
        <v-list-item
          v-for="item in queue"
          :key="item.id"
          :title="item.file.name"
          :subtitle="item.error || getFileSize(item.file.size)"
          :base-color="item.status === 'error' ? 'error' : undefined"
        >
          <v-progress-linear
            v-if="item.status === 'uploading'"
            class="mt-2"
            :aria-label="item.file.name"
            :indeterminate="item.progress === 100"
            :model-value="item.progress"
          />
          <template #append>
            <v-icon
              v-if="item.status === 'done'"
              color="success"
              icon="i-mdi:check"
              :aria-label="
                $formatMessage({
                  description:
                    'Upload books view: label of the icon shown when a file was uploaded',
                  defaultMessage: 'Uploaded',
                  id: 'KWMZeG',
                })
              "
            />
            <v-btn
              v-else-if="item.status !== 'uploading'"
              icon="i-mdi:close"
              variant="text"
              :disabled="uploading"
              :aria-label="
                $formatMessage({
                  description:
                    'Upload books view: label of the button to remove a file from the list',
                  defaultMessage: 'Remove',
                  id: 'QRQi7N',
                })
              "
              @click="queue = queue.filter((it) => it.id !== item.id)"
            />
          </template>
        </v-list-item>
      </v-list>

      <v-alert
        v-if="!uploading && queue.some((it) => it.status === 'done')"
        type="success"
        variant="tonal"
        class="my-4"
        :text="
          $formatMessage({
            description: 'Upload books view: message shown when files were uploaded',
            defaultMessage: 'The uploaded books are being added to the library',
            id: 'yce+7M',
          })
        "
      />

      <div class="d-flex justify-end ga-2">
        <v-btn
          v-if="uploading"
          :text="
            $formatMessage({
              description: 'Upload books view: cancel button',
              defaultMessage: 'Cancel',
              id: 'RTVlzp',
            })
          "
          @click="abortController?.abort()"
        />
        <v-btn
          color="primary"
          :disabled="!destination || remaining.length === 0"
          :loading="uploading"
          :text="
            $formatMessage({
              description: 'Upload books view: upload button',
              defaultMessage: 'Upload',
              id: '5ab1Ki',
            })
          "
          @click="startUpload()"
        />
      </div>
    </template>
  </v-container>
</template>

<script lang="ts" setup>
import { useEventListener } from '@vueuse/core'
import { defineMessage, useIntl } from 'vue-intl'
import { useDisplay } from 'vuetify'
import { isApiErrorWithCause } from '@/api/komga-client'
import { uploadBook, type UploadDestination } from '@/api/upload'
import { useLibraries } from '@/colada/libraries'
import { useErrorCodeFormatter } from '@/composables/errorCodeFormatter'
import { getFileSize } from '@/functions/filesize'
import type { SeriesDto } from '@/generated/openapi'
import { useMessagesStore } from '@/stores/messages'
import { commonMessages } from '@/utils/i18n/common-messages'

type QueueItem = {
  id: number
  file: File
  status: 'pending' | 'uploading' | 'done' | 'error'
  progress: number
  error: string
}

const extensions = ['.cbz', '.zip', '.cbr', '.rar', '.pdf', '.epub']

const intl = useIntl()
const display = useDisplay()
const messagesStore = useMessagesStore()
const { convertErrorCodes } = useErrorCodeFormatter()
const { data: libraries } = useLibraries()

const destinationType = ref<'folder' | 'series'>('folder')
const libraryId = ref<string>()
const folder = ref('')
const series = ref<SeriesDto>()

const destination = computed<UploadDestination | undefined>(() => {
  if (destinationType.value === 'series')
    return series.value && { libraryId: series.value.libraryId, seriesId: series.value.id }
  const folderName = folder.value?.trim()
  return libraryId.value && folderName
    ? { libraryId: libraryId.value, folder: folderName }
    : undefined
})

const queue = ref<QueueItem[]>([])
const remaining = computed(() => queue.value.filter((it) => it.status !== 'done'))
const uploading = ref(false)
const abortController = ref<AbortController>()
let nextId = 0

function addFiles(files: File | File[]) {
  // start a new batch, so that files that failed are not sent to another series by mistake
  queue.value = queue.value.filter((it) => it.status === 'pending')
  for (const file of [files].flat()) {
    const known = queue.value.some((it) => it.file.name === file.name && it.file.size === file.size)
    if (!known) queue.value.push({ id: nextId++, file, status: 'pending', progress: 0, error: '' })
  }
}

async function startUpload() {
  const target = destination.value
  if (!target || uploading.value) return

  const controller = new AbortController()
  abortController.value = controller
  uploading.value = true
  // one at a time, so that a slow connection is not shared between files
  for (const item of remaining.value) {
    if (controller.signal.aborted) break
    Object.assign(item, { status: 'uploading', progress: 0, error: '' })
    try {
      await uploadBook(item.file, target, {
        signal: controller.signal,
        onProgress: (percent) => (item.progress = percent),
      })
      item.status = 'done'
    } catch (error) {
      if (controller.signal.aborted) item.status = 'pending'
      else Object.assign(item, { status: 'error', error: getErrorMessage(error) })
    }
  }
  uploading.value = false
}

function getErrorMessage(error: unknown): string {
  if (!isApiErrorWithCause(error)) return intl.formatMessage(commonMessages.networkError)
  if (error.cause.status === 413) return intl.formatMessage(tooLargeMessage)
  return convertErrorCodes(error.cause.message) || `HTTP ${error.cause.status}`
}

function handleReject() {
  messagesStore.messages.push(unsupportedFileTypeMessage)
}

useEventListener(window, 'beforeunload', (event: BeforeUnloadEvent) => {
  if (uploading.value) event.preventDefault()
})

onBeforeRouteLeave(
  () => !uploading.value || window.confirm(intl.formatMessage(confirmLeaveMessage)),
)

onBeforeUnmount(() => abortController.value?.abort())

const unsupportedFileTypeMessage = defineMessage({
  description: 'Upload books view: error message when choosing an unsupported file type',
  defaultMessage: 'File type not supported',
  id: 'ttLYcE',
})
const tooLargeMessage = defineMessage({
  description: 'Upload books view: error message when a reverse proxy refuses a large file',
  defaultMessage: 'The file is larger than what the reverse proxy allows',
  id: 'Dr1ARJ',
})
const confirmLeaveMessage = defineMessage({
  description: 'Upload books view: confirmation when leaving the page during an upload',
  defaultMessage: 'Books are still being uploaded. Leave and cancel the upload?',
  id: 'PmbQEz',
})
</script>

<route lang="yaml">
meta:
  requiresRole: ADMIN
</route>
