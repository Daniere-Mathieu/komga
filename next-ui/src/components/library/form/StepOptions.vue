<template>
  <v-container fluid>
    <v-row>
      <v-col cols="auto">
        <div
          v-ktooltip:bottom="{
            text: $formatMessage(commonMessages.resourceIntensive),
            openOnClick: true,
            clickFade: 2500,
          }"
          class="text-label-large d-flex ga-2 align-center"
        >
          <div>
            {{
              $formatMessage({
                description: 'Form add/edit library: Options - section header for analysis',
                defaultMessage: 'Analysis',
                id: 'O/3awV',
              })
            }}
          </div>
          <v-icon
            size="small"
            color="warning"
            icon="i-mdi:alert-circle-outline"
          />
        </div>

        <v-checkbox
          v-model="model.hashFiles"
          :label="
            $formatMessage({
              description: 'Form add/edit library: Options - hash files',
              defaultMessage: 'Compute hash for files',
              id: 'wJaip6',
            })
          "
          hide-details
        >
          <template #append>
            <v-icon
              v-ktooltip:bottom="{
                text: $formatMessage({
                  description: 'Form add/edit library: Options - hash files - information tooltip',
                  defaultMessage: 'Required to restore from trash and detect duplicate files',
                  id: '/8sSxS',
                }),
                openOnClick: true,
                clickFade: 2500,
              }"
              icon="i-mdi:information-outline"
            ></v-icon>
          </template>
        </v-checkbox>

        <v-checkbox
          v-model="model.hashPages"
          :label="
            $formatMessage({
              description: 'Form add/edit library: Options - hash pages',
              defaultMessage: 'Compute hash for pages',
              id: '0qntYX',
            })
          "
          hide-details
        >
          <template #append>
            <v-icon
              v-ktooltip:bottom="{
                text: $formatMessage({
                  description: 'Form add/edit library: Options - hash pages - information tooltip',
                  defaultMessage: 'Required for detecting duplicate pages',
                  id: 'Pj29A+',
                }),
                openOnClick: true,
                clickFade: 2500,
              }"
              icon="i-mdi:information-outline"
            ></v-icon>
          </template>
        </v-checkbox>

        <v-checkbox
          v-model="model.hashKoreader"
          :label="
            $formatMessage({
              description: 'Form add/edit library: Options - koreader hash',
              defaultMessage: 'Compute hash for KOReader',
              id: 'nXFVsQ',
            })
          "
          hide-details
        >
          <template #append>
            <v-icon
              v-ktooltip:bottom="{
                text: $formatMessage({
                  description:
                    'Form add/edit library: Options - koreader hash - information tooltip',
                  defaultMessage: 'Enable this if you use KOReader Sync',
                  id: 'DNmepU',
                }),
                openOnClick: true,
                clickFade: 2500,
              }"
              icon="i-mdi:information-outline"
            ></v-icon>
          </template>
        </v-checkbox>

        <v-checkbox
          v-model="model.analyzeDimensions"
          :label="
            $formatMessage({
              description: 'Form add/edit library: Options - analyze page dimensions',
              defaultMessage: 'Analyze pages dimensions',
              id: 'STdfYg',
            })
          "
          hide-details
        >
          <template #append>
            <v-icon
              v-ktooltip:bottom="{
                text: $formatMessage({
                  description:
                    'Form add/edit library: Options - analyze page dimensions - information tooltip',
                  defaultMessage: 'Required for the WebReader to detect landscape pages',
                  id: 'ByRsV9',
                }),
                openOnClick: true,
                clickFade: 2500,
              }"
              icon="i-mdi:information-outline"
            ></v-icon>
          </template>
        </v-checkbox>
      </v-col>
    </v-row>

    <v-divider class="mb-4" />

    <v-row>
      <v-col>
        <div class="text-label-large">
          {{
            $formatMessage({
              description: 'Form add/edit library: Options - section header for file management',
              defaultMessage: 'File management',
              id: 'rks1H9',
            })
          }}
        </div>
        <v-checkbox
          v-model="model.repairExtensions"
          :label="
            $formatMessage({
              description: 'Form add/edit library: Options - repair extensions',
              defaultMessage: 'Automatically repair incorrect file extensions',
              id: 'RwuMl5',
            })
          "
          hide-details
        />

        <v-checkbox
          v-model="model.convertToCbz"
          :label="
            $formatMessage({
              description: 'Form add/edit library: Options - convert to cbz',
              defaultMessage: 'Automatically convert CBR to CBZ',
              id: 'b1hvh9',
            })
          "
          hide-details
        />
      </v-col>
    </v-row>

    <v-divider class="mb-4" />

    <v-row>
      <v-col>
        <div class="text-label-large">
          {{
            $formatMessage({
              description: 'Form add/edit library: Options - section header for encryption',
              defaultMessage: 'Encryption',
              id: '8111yi',
            })
          }}
        </div>
        <v-checkbox
          v-model="model.encryptBooks"
          :label="
            $formatMessage({
              description: 'Form add/edit library: Options - encrypt books',
              defaultMessage: 'Encrypt books and local artwork',
              id: 'y1uFAD',
            })
          "
          hide-details
        >
          <template #append>
            <v-icon
              v-ktooltip:bottom="{
                text: $formatMessage({
                  description:
                    'Form add/edit library: Options - encrypt books - information tooltip',
                  defaultMessage: 'Requires an encryption key in the server configuration',
                  id: 'HLLKEz',
                }),
                openOnClick: true,
                clickFade: 2500,
              }"
              icon="i-mdi:information-outline"
            ></v-icon>
          </template>
        </v-checkbox>

        <v-alert
          v-if="model.encryptBooks && !wasEncrypted"
          class="mb-4"
          type="warning"
          variant="tonal"
          :text="
            $formatMessage({
              description: 'Form add/edit library: Options - encrypt books - warning when enabling',
              defaultMessage:
                'Existing files will be replaced by encrypted ones that other programs cannot open. Back up your books and your encryption key first: if the key is lost, the books are lost.',
              id: 'fv/wnj',
            })
          "
        />

        <template v-if="!model.encryptBooks && wasEncrypted">
          <v-alert
            type="info"
            variant="tonal"
            :text="
              $formatMessage({
                description:
                  'Form add/edit library: Options - encrypt books - notice when disabling',
                defaultMessage:
                  'Files that are already encrypted stay encrypted, and can still be read with Komga.',
                id: 'AHbH6j',
              })
            "
          />
          <v-checkbox
            v-model="model.decryptBooks"
            :label="
              $formatMessage({
                description: 'Form add/edit library: Options - decrypt books',
                defaultMessage: 'Decrypt existing files',
                id: 'N5tKI+',
              })
            "
            hide-details
          />
        </template>
      </v-col>
    </v-row>

    <v-divider class="mb-4" />

    <v-row>
      <v-col>
        <div class="text-label-large">
          {{
            $formatMessage({
              description: 'Form add/edit library: Options - section header for series cover',
              defaultMessage: 'Series cover',
              id: 'Bewgy6',
            })
          }}
        </div>
      </v-col>
    </v-row>
    <v-row>
      <v-col>
        <v-select
          v-model="model.seriesCover"
          :items="seriesCoverOptions"
        />
      </v-col>
    </v-row>
  </v-container>
</template>

<script setup lang="ts">
import { useIntl } from 'vue-intl'
import { SeriesCoverValues, seriesCoverMessages } from '@/types/SeriesCover'
import { commonMessages } from '@/utils/i18n/common-messages'
import type { LibraryCreationDto } from '@/generated/openapi'

type LibraryCreationOptions = Pick<
  LibraryCreationDto,
  | 'hashFiles'
  | 'hashPages'
  | 'hashKoreader'
  | 'analyzeDimensions'
  | 'repairExtensions'
  | 'convertToCbz'
  | 'seriesCover'
  | 'encryptBooks'
> & {
  /** Whether to also decrypt the existing files, when encryption is being disabled */
  decryptBooks?: boolean
}

const model = defineModel<LibraryCreationOptions>({ required: true })

const { wasEncrypted = false } = defineProps<{
  /** Whether encryption is currently enabled for the library, regardless of the changes in the form */
  wasEncrypted?: boolean
}>()

const intl = useIntl()

const seriesCoverOptions = SeriesCoverValues.map((x) => ({
  title: intl.formatMessage(seriesCoverMessages[x]),
  value: x,
}))
</script>
