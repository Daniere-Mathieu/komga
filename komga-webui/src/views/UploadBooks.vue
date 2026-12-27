<template>
  <v-container fluid class="pa-6">
    <v-radio-group v-model="destinationType" row :disabled="uploading">
      <v-radio value="folder" :label="$t('book_upload.destination_new_series')"/>
      <v-radio value="series" :label="$t('book_upload.destination_existing_series')"/>
    </v-radio-group>

    <v-row v-if="destinationType === 'folder'">
      <v-col cols="12" sm="6">
        <v-select
          v-model="libraryId"
          :items="$store.getters.getLibraries"
          item-text="name"
          item-value="id"
          :label="$t('book_upload.field_library')"
          :disabled="uploading"
        />
      </v-col>
      <v-col cols="12" sm="6">
        <v-text-field
          v-model="folder"
          :label="$t('book_upload.field_folder')"
          :hint="$t('book_upload.field_folder_hint')"
          persistent-hint
          :disabled="uploading"
        />
      </v-col>
    </v-row>
    <template v-else>
      <v-btn @click="modalSeriesPicker = true" :disabled="uploading">
        {{ series ? series.metadata.title : $t('book_import.button_select_series') }}
      </v-btn>
      <series-picker-dialog v-model="modalSeriesPicker" :series.sync="series" :include-oneshots="false"/>
    </template>

    <drop-zone
      ref="dropZone"
      class="my-6 pa-8"
      :accept="extensions.join(',')"
      :label="$t('book_upload.choose_books')"
      :disabled="uploading"
      @on-input-change="addFiles"
    />

    <template v-if="queue.length > 0">
      <v-list>
        <v-list-item v-for="item in queue" :key="item.id">
          <v-list-item-content>
            <v-list-item-title>{{ item.file.name }}</v-list-item-title>
            <v-list-item-subtitle v-if="item.error" class="error--text">{{ item.error }}</v-list-item-subtitle>
            <v-progress-linear
              v-if="item.status === 'uploading'"
              class="mt-2"
              :indeterminate="item.progress === 100"
              :value="item.progress"
            />
          </v-list-item-content>
          <v-list-item-action>
            <v-icon v-if="item.status === 'done'" color="success" :aria-label="$t('book_upload.uploaded')">mdi-check</v-icon>
            <v-btn
              v-else-if="item.status !== 'uploading'"
              icon
              :disabled="uploading"
              :aria-label="$t('book_upload.remove')"
              @click="queue = queue.filter(it => it.id !== item.id)"
            >
              <v-icon>mdi-close</v-icon>
            </v-btn>
          </v-list-item-action>
        </v-list-item>
      </v-list>

      <v-alert v-if="!uploading && queue.some(it => it.status === 'done')" type="success" text>
        {{ $t('book_upload.success') }}
      </v-alert>

      <v-row justify="end" class="mt-2">
        <v-col cols="auto" v-if="uploading">
          <v-btn text @click="cancelUpload">{{ $t('common.cancel') }}</v-btn>
        </v-col>
        <v-col cols="auto">
          <v-btn
            color="primary"
            :disabled="!destination || remaining.length === 0"
            :loading="uploading"
            @click="startUpload"
          >{{ $t('book_upload.button_upload') }}
          </v-btn>
        </v-col>
      </v-row>
    </template>
  </v-container>
</template>

<script lang="ts">
import Vue from 'vue'
import DropZone from '@/components/DropZone.vue'
import SeriesPickerDialog from '@/components/dialogs/SeriesPickerDialog.vue'
import {convertErrorCodes} from '@/functions/error-codes'
import {ERROR, ErrorEvent} from '@/types/events'
import {BookUploadDestination} from '@/types/komga-libraries'
import {SeriesDto} from '@/types/komga-series'

interface QueueItem {
  id: number,
  file: File,
  status: 'pending' | 'uploading' | 'done' | 'error',
  progress: number,
  error: string,
}

export default Vue.extend({
  name: 'UploadBooks',
  components: {DropZone, SeriesPickerDialog},
  data: () => ({
    extensions: ['.cbz', '.zip', '.cbr', '.rar', '.pdf', '.epub'],
    destinationType: 'folder' as 'folder' | 'series',
    libraryId: '',
    folder: '',
    series: undefined as SeriesDto | undefined,
    modalSeriesPicker: false,
    queue: [] as QueueItem[],
    nextId: 0,
    uploading: false,
    abortController: undefined as AbortController | undefined,
  }),
  computed: {
    destination(): BookUploadDestination | undefined {
      if (this.destinationType === 'series')
        return this.series ? {libraryId: this.series.libraryId, seriesId: this.series.id} : undefined
      const folder = this.folder.trim()
      return this.libraryId && folder ? {libraryId: this.libraryId, folder: folder} : undefined
    },
    remaining(): QueueItem[] {
      return this.queue.filter(it => it.status !== 'done')
    },
  },
  created() {
    window.addEventListener('beforeunload', this.warnBeforeUnload)
  },
  beforeDestroy() {
    window.removeEventListener('beforeunload', this.warnBeforeUnload)
    this.cancelUpload()
  },
  beforeRouteLeave(to, from, next) {
    if (this.uploading && !window.confirm(this.$t('book_upload.confirm_leave').toString())) next(false)
    else next()
  },
  methods: {
    warnBeforeUnload(event: BeforeUnloadEvent) {
      if (this.uploading) {
        event.preventDefault()
        event.returnValue = ''
      }
    },
    addFiles(files: File[]) {
      (this.$refs.dropZone as any).reset()
      const supported = files.filter(file => this.extensions.some(it => file.name.toLowerCase().endsWith(it)))
      if (supported.length < files.length)
        this.$eventHub.$emit(ERROR, {message: convertErrorCodes('ERR_1043')} as ErrorEvent)

      // start a new batch, so that files that failed are not sent to another series by mistake
      this.queue = this.queue.filter(it => it.status === 'pending')
      supported
        .filter(file => !this.queue.some(it => it.file.name === file.name && it.file.size === file.size))
        .forEach(file => this.queue.push({id: this.nextId++, file: file, status: 'pending', progress: 0, error: ''}))
    },
    async startUpload() {
      const destination = this.destination
      if (!destination || this.uploading) return

      const controller = new AbortController()
      this.abortController = controller
      this.uploading = true
      // one at a time, so that a slow connection is not shared between files
      for (const item of this.remaining) {
        if (controller.signal.aborted) break
        Object.assign(item, {status: 'uploading', progress: 0, error: ''})
        try {
          await this.$komgaLibraries.uploadBook(item.file, destination, percent => item.progress = percent, controller.signal)
          item.status = 'done'
        } catch (e) {
          if (controller.signal.aborted) item.status = 'pending'
          else Object.assign(item, {status: 'error', error: convertErrorCodes(e.message)})
        }
      }
      this.uploading = false
    },
    cancelUpload() {
      this.abortController?.abort()
    },
  },
})
</script>
