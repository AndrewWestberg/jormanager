import { afterEach, describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import { mount } from '@vue/test-utils'
import StackedBarChart from '@/components/StackedBarChart.vue'

interface CapturedBarOptions {
  chart: { id: string; type: string; stacked: boolean; animations: { enabled: boolean } }
  plotOptions: { bar: { horizontal: boolean; barHeight: string; borderRadius: number } }
  colors: string[]
  xaxis: { type: string; categories: string[] }
  yaxis: { max: number }
  tooltip: {
    enabled: boolean
    theme: string
    y: {
      formatter: (val: number, opts?: { dataPointIndex?: number; seriesIndex?: number }) => string
    }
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
})

function mountStackedBar(props: InstanceType<typeof StackedBarChart>['$props']) {
  const wrapper = mount(StackedBarChart, {
    props,
    global: {
      stubs: {
        apexchart: ApexChartStub,
        'font-awesome-icon': true
      }
    }
  })
  wrappers.push(wrapper)
  return wrapper
}

describe('StackedBarChart.vue', () => {
  it('renders empty state when categories are empty and displays inline legend without static window badge or Expired badge', () => {
    const wrapper = mountStackedBar({
      title: 'KES Days Remaining',
      categories: [],
      series: [
        { name: 'Low', data: [] },
        { name: 'Ok', data: [] },
        { name: 'All Good', data: [] }
      ]
    })

    expect(wrapper.find('.jm-chart-title').text()).toBe('KES Days Remaining')
    expect(wrapper.text()).toContain('Days')
    expect(wrapper.text()).toContain('Critical')
    expect(wrapper.text()).toContain('Warning')
    expect(wrapper.text()).toContain('Healthy')
    expect(wrapper.text()).not.toContain('93d KES Window')
    expect(wrapper.text()).not.toContain('Expired')
    expect(wrapper.findComponent(ApexChartStub).exists()).toBe(false)
    expect(wrapper.find('.jm-chart-empty').exists()).toBe(true)
    expect(wrapper.find('.jm-chart-empty').text()).toContain('Awaiting Block Producer KES telemetry')
  })

  it('passes healthy series unchanged and configures horizontal stacked 93-day bar options', () => {
    const healthySeries = [
      { name: 'Low', data: [5, 4.5] },
      { name: 'Ok', data: [15, 0] },
      { name: 'All Good', data: [40, 0] }
    ]

    const wrapper = mountStackedBar({
      title: 'Core KES Readiness!',
      categories: ['alpha-core (60d)', 'beta-core (4.5d)'],
      series: healthySeries
    })

    expect(wrapper.find('.jm-chart-empty').exists()).toBe(false)
    expect(wrapper.find('.jm-pill-rose').exists()).toBe(false)

    const apex = wrapper.findComponent(ApexChartStub)
    expect(apex.attributes('data-type')).toBe('bar')
    expect(apex.attributes('data-height')).toBe('260')
    expect(apex.props('series')).toBe(healthySeries)

    const options = apex.props('options') as CapturedBarOptions
    expect(options.chart.id).toBe('stacked-bar-chart-core-kes-readiness-')
    expect(options.chart.stacked).toBe(true)
    expect(options.plotOptions.bar.horizontal).toBe(true)
    expect(options.colors).toEqual(['#f43f5e', '#f59e0b', '#10b981'])
    expect(options.xaxis.categories).toEqual(['alpha-core (60d)', 'beta-core (4.5d)'])
    expect(options.yaxis.max).toBe(93)
  })

  it('detects zero, negative, and missing-index expired categories, injects 1.5 stub bars, and formats tooltips accurately', async () => {
    const wrapper = mountStackedBar({
      title: 'KES Days Remaining',
      categories: ['expired-zero', 'healthy-node', 'expired-missing'],
      series: [
        { name: 'Low', data: [0, 5] },
        { name: 'Ok', data: [0, 15] },
        { name: 'All Good', data: [0, 22.25] }
      ]
    })

    const expiredPill = wrapper.find('.jm-pill-rose')
    expect(expiredPill.exists()).toBe(true)
    expect(expiredPill.text()).toBe('2 Expired')

    const apex = wrapper.findComponent(ApexChartStub)
    expect(apex.props('series')).toEqual([
      { name: 'Low', data: [1.5, 5, 1.5] },
      { name: 'Ok', data: [0, 15, 0] },
      { name: 'All Good', data: [0, 22.25, 0] }
    ])

    const formatter = (apex.props('options') as CapturedBarOptions).tooltip.y.formatter
    // Expired category: series 0 / undefined shows "Expired (0.0 days)", higher series show "0.0 days"
    expect(formatter(1.5, { dataPointIndex: 0, seriesIndex: 0 })).toBe('Expired (0.0 days)')
    expect(formatter(1.5, { dataPointIndex: 0 })).toBe('Expired (0.0 days)')
    expect(formatter(0, { dataPointIndex: 0, seriesIndex: 1 })).toBe('0.0 days')
    expect(formatter(0, { dataPointIndex: 2, seriesIndex: 2 })).toBe('0.0 days')

    // Healthy category: formats to 1 decimal place
    expect(formatter(5, { dataPointIndex: 1, seriesIndex: 0 })).toBe('5.0 days')
    expect(formatter(22.25, { dataPointIndex: 1, seriesIndex: 2 })).toBe('22.3 days')

    // Fallback when opts is omitted
    expect(formatter(0)).toBe('Expired (0.0 days)')
    expect(formatter(-1)).toBe('Expired (0.0 days)')
    expect(formatter(12.34)).toBe('12.3 days')

    // Reactively clears expired badge and stub bars when KES keys are rotated
    await wrapper.setProps({
      categories: ['rotated-zero', 'healthy-node'],
      series: [
        { name: 'Low', data: [5, 5] },
        { name: 'Ok', data: [15, 15] },
        { name: 'All Good', data: [73, 22.25] }
      ]
    })

    expect(wrapper.find('.jm-pill-rose').exists()).toBe(false)
    expect(apex.props('series')).toEqual([
      { name: 'Low', data: [5, 5] },
      { name: 'Ok', data: [15, 15] },
      { name: 'All Good', data: [73, 22.25] }
    ])
  })
})
