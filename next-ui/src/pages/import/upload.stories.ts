import type { Meta, StoryObj } from '@storybook/vue3-vite'

import UploadBooks from './upload.vue'
import SnackQueue from '@/components/SnackQueue.vue'
import { handleUploadBook } from '@/generated/openapi/msw.gen'
import { HttpResponse } from 'msw'
import { expect, fireEvent, screen, userEvent, waitFor } from 'storybook/test'

const meta = {
  component: UploadBooks,
  render: (args: object) => ({
    components: { UploadBooks, SnackQueue },
    setup() {
      return { args }
    },
    template: '<UploadBooks /><SnackQueue/>',
  }),
  parameters: {
    // More on how to position stories at: https://storybook.js.org/docs/configure/story-layout
    docs: {
      description: {
        component: '',
      },
    },
  },
  args: {},
} satisfies Meta<typeof UploadBooks>

export default meta
type Story = StoryObj<typeof meta>

export const Default: Story = {
  args: {},
}

const uploaded: string[] = []

export const Uploaded: Story = {
  beforeEach({ msw }) {
    uploaded.length = 0
    msw.use(
      handleUploadBook(({ request }) => {
        const params = new URL(request.url).searchParams
        const fileName = params.get('fileName')!
        if (fileName === 'existing.cbz' && !uploaded.includes('retry')) {
          uploaded.push('retry')
          return HttpResponse.json({ message: 'ERR_1021' }, { status: 409 })
        }
        uploaded.push(`${params.get('folder')}/${fileName}`)
        return new HttpResponse(null, { status: 202 })
      }),
    )
  },
  play: async ({ canvas, canvasElement }) => {
    const button = () => canvas.getByRole('button', { name: 'Upload' })
    const fileInput = canvasElement.querySelector('input[type="file"]')
    if (!fileInput) {
      throw new Error('Could not find an input element with type="file"')
    }
    await fireEvent.change(fileInput, {
      target: { files: [new File(['1'], '[Group] a & b #1.cbz'), new File(['2'], 'existing.cbz')] },
    })
    await waitFor(() => expect(button()).toBeDisabled())

    await userEvent.click(canvas.getByRole('combobox', { name: /library/i }), {
      pointerEventsCheck: 0,
    })
    await userEvent.click((await screen.findAllByRole('option'))[0]!, {
      pointerEventsCheck: 0,
    })
    await userEvent.type(canvas.getByLabelText('Series folder'), ' New series ')
    await userEvent.click(button())

    // the file that failed stays in the list, and can be sent again
    await expect(await canvas.findByText('Destination file already exists')).toBeVisible()
    await userEvent.click(button())
    await waitFor(() => expect(canvas.getAllByLabelText('Uploaded')).toHaveLength(2))
    await expect(uploaded).toEqual([
      'New series/[Group] a & b #1.cbz',
      'retry',
      'New series/existing.cbz',
    ])
  },
}
