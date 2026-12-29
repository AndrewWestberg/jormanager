import { afterEach, describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import { mount } from '@vue/test-utils'
import moment from 'moment-timezone'
import NodeChart from '@/components/NodeChart.vue'
import { useJorManagerStore } from '@/stores/jormanager'

interface CapturedChartOptions {
  chart: { id: string; animations: { enabled: boolean }; toolbar: { show: boolean }; zoom: { enabled: boolean } }
  theme: { mode: string }
  colors: string[]
  xaxis: {
    type: string
    labels: { formatter: (value: string, timestamp: number) => string }
  }
  yaxis: {
    min?: number
    forceNiceScale: boolean
    labels: { formatter: (val: number) => string }
  }
  stroke: { curve: string; width: number }
  legend: { show: boolean }
  markers: {
    size: number
    discrete: Array<{ seriesIndex: number; dataPointIndex: number; fillColor: string; size: number }>
  }
}

const ApexChartStub = defineComponent({
  name: 'ApexChartStub',
  props: {
    type: { type: String, default: '' },
    height: { type: [String, Number], default: '' },
    options: { type: Object, default: () => ({}) },
    series: { type: Array, default: () => [] }
  },
  setup(props) {
    return () =>
      h('div', {
        class: 'apexchart-stub',
        'data-type': props.type,
        'data-height': String(props.height)
      })
  }
})

const wrappers: Array<{ unmount: () => void }> = []

afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  setActivePinia(undefined)
})

function mountChart(props: InstanceType<typeof NodeChart>['$props'], pinia?: Pinia | null) {
  const resolvedPinia = pinia === undefined ? createPinia() : pinia
  if (resolvedPinia) {
    setActivePinia(resolvedPinia)
  } else {
    setActivePinia(undefined)
  }
  const wrapper = mount(NodeChart, {
    props,
    global: {
      plugins: resolvedPinia ? [resolvedPinia] : [],
      config: resolvedPinia ? undefined : { warnHandler: () => {} },
      stubs: {
        apexchart: ApexChartStub,
        'font-awesome-icon': true
      }
    }
  })
  wrappers.push(wrapper)
  return wrapper
}

describe('NodeChart.vue', () => {
  it('renders empty state placeholder when series is empty and omits inline legend', () => {
    const wrapper = mountChart({
      title: 'Block Height',
      unit: 'Blocks',
      series: []
    })

    expect(wrapper.find('.jm-chart-title').text()).toBe('Block Height')
    expect(wrapper.find('.jm-chart-unit').text()).toBe('Blocks')
    expect(wrapper.find('.jm-chart-legend').exists()).toBe(false)
    expect(wrapper.findComponent(ApexChartStub).exists()).toBe(false)
    expect(wrapper.find('.jm-chart-empty').exists()).toBe(true)
    expect(wrapper.find('.jm-chart-empty').text()).toContain('Awaiting telemetry')
  })

  it('renders apexchart without inline legend entries when series entries have no data points yet', () => {
    const wrapper = mountChart({
      title: 'Outgoing Peers',
      series: [{ name: 'relay-1', data: [] }]
    })

    expect(wrapper.findComponent(ApexChartStub).exists()).toBe(true)
    expect(wrapper.find('.jm-chart-empty').exists()).toBe(false)
    expect(wrapper.find('.jm-chart-legend').exists()).toBe(false)
  })

  it('formats live latest values with locale separators, renders inline legend without healthy pills, and marks trailing null samples as Stale', () => {
    const wrapper = mountChart({
      title: 'Chain Tip Height',
      series: [
        { name: 'core-1', data: [[1000, 11482909], [2000, 11482910]] },
        { name: 'relay-2', data: [[1000, 11482905], [2000, null]] }
      ],
      colorMap: {
        'core-1': '#10b981',
        'relay-2': '#38bdf8'
      }
    })

    const entries = wrapper.findAll('.jm-legend-entry')
    expect(entries).toHaveLength(2)

    expect(entries[0].text()).toContain('core-1')
    expect(entries[0].find('strong').text()).toBe((11482910).toLocaleString())
    expect(entries[0].classes()).not.toContain('jm-pill-rose')
    expect(entries[0].find('.jm-dot').attributes('style')).toContain('rgb(16, 185, 129)')

    expect(entries[1].text()).toContain('relay-2')
    expect(entries[1].find('strong').exists()).toBe(false)
    expect(entries[1].text()).toContain('Stale')
    expect(entries[1].classes()).toContain('jm-pill-rose')

    // Isolated lone reading before null gap gets a discrete marker so it is never invisible
    const options = wrapper.findComponent(ApexChartStub).props('options') as CapturedChartOptions
    expect(options.legend.show).toBe(false)
    expect(options.markers.discrete).toEqual([
      expect.objectContaining({ seriesIndex: 1, dataPointIndex: 0, fillColor: '#38bdf8', size: 4 })
    ])
  })

  it('resolves colors following precedence: colorMap > colors record > store.nodeColorMap > colors array > fallbackPalette (including without Pinia)', () => {
    // Without active Pinia: falls back to colors array and cycling fallbackPalette
    const noPiniaWrapper = mountChart(
      {
        title: 'Peers (No Pinia)',
        series: [
          { name: 'n0', data: [[1, 1]] },
          { name: 'n1', data: [[1, 2]] },
          { name: 'n2', data: [[1, 3]] },
          { name: 'n3', data: [[1, 4]] },
          { name: 'n4', data: [[1, 5]] },
          { name: 'n5', data: [[1, 6]] },
          { name: 'n6', data: [[1, 7]] }
        ],
        colors: ['#111111']
      },
      null
    )

    const noPiniaOptions = noPiniaWrapper.findComponent(ApexChartStub).props('options') as CapturedChartOptions
    expect(noPiniaOptions.colors).toEqual([
      '#111111', // props.colors[0]
      '#818cf8', // fallbackPalette[1]
      '#10b981', // fallbackPalette[2]
      '#f59e0b', // fallbackPalette[3]
      '#f43f5e', // fallbackPalette[4]
      '#38bdf8', // fallbackPalette[5 % 5 === 0]
      '#818cf8' // fallbackPalette[6 % 5 === 1]
    ])

    // With active Pinia + colorMap + colors record
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.nodeColorMap = {
      'from-color-map': '#aaaaaa',
      'from-colors-record': '#bbbbbb',
      'from-store': '#cccccc'
    }

    const wrapper = mountChart(
      {
        title: 'Precedence Check',
        series: [
          { name: 'from-color-map', data: [[1, 10]] },
          { name: 'from-colors-record', data: [[1, 20]] },
          { name: 'from-store', data: [[1, 30]] },
          { name: 'unmapped', data: [[1, 40]] }
        ],
        colorMap: {
          'from-color-map': '#010101'
        },
        colors: {
          'from-color-map': '#999999',
          'from-colors-record': '#020202'
        }
      },
      pinia
    )

    const options = wrapper.findComponent(ApexChartStub).props('options') as CapturedChartOptions
    expect(options.colors).toEqual([
      '#010101', // colorMap wins over colors record & store
      '#020202', // colors record wins over store
      '#cccccc', // store.nodeColorMap
      '#f59e0b' // fallbackPalette[3]
    ])
  })

  it('computes chart options, metric axis formatters, and updates reactively when props change', async () => {
    const wrapper = mountChart({
      title: 'Transactions / Sec (Live)',
      series: [{ name: 'bp-1', data: [[1700000000000, 12.6]] }],
      min: 0,
      curve: 'stepline'
    })

    const apex = wrapper.findComponent(ApexChartStub)
    expect(apex.attributes('data-type')).toBe('area')
    expect(apex.attributes('data-height')).toBe('260')

    const initialOptions = apex.props('options') as CapturedChartOptions
    expect(initialOptions.chart.id).toBe('node-chart-transactions-sec-live-')
    expect(initialOptions.chart.animations.enabled).toBe(false)
    expect(initialOptions.chart.toolbar.show).toBe(false)
    expect(initialOptions.chart.zoom.enabled).toBe(false)
    expect(initialOptions.theme.mode).toBe('dark')
    expect(initialOptions.stroke.curve).toBe('stepline')
    expect(initialOptions.yaxis.min).toBe(0)

    const sampleTimestamp = 1700000000000
    expect(initialOptions.xaxis.labels.formatter('', sampleTimestamp)).toBe(moment(sampleTimestamp).format('LTS'))
    expect(initialOptions.yaxis.labels.formatter(1234.6)).toBe((1235).toLocaleString())
    expect(initialOptions.yaxis.labels.formatter(0)).toBe('0')
    expect(initialOptions.yaxis.labels.formatter(Number.NaN)).toBe('')
    expect(initialOptions.yaxis.labels.formatter(Number.POSITIVE_INFINITY)).toBe('')

    // Update props reactively: node goes stale, curve & min & colorMap update
    await wrapper.setProps({
      title: 'Updated Metric',
      series: [
        { name: 'bp-1', data: [[1700000000000, 12.6], [1700000005000, null]] },
        { name: 'relay-1', data: [[1700000005000, 88]] }
      ],
      colorMap: { 'bp-1': '#f43f5e', 'relay-1': '#10b981' },
      min: 5,
      curve: 'straight'
    })

    const updatedEntries = wrapper.findAll('.jm-legend-entry')
    expect(updatedEntries).toHaveLength(2)
    expect(updatedEntries[0].text()).toContain('Stale')
    expect(updatedEntries[1].find('strong').text()).toBe('88')

    const updatedOptions = apex.props('options') as CapturedChartOptions
    expect(updatedOptions.chart.id).toBe('node-chart-updated-metric')
    expect(updatedOptions.stroke.curve).toBe('straight')
    expect(updatedOptions.yaxis.min).toBe(5)
    expect(updatedOptions.colors).toEqual(['#f43f5e', '#10b981'])
  })
})
