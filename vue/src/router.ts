import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'dashboard',
    meta: { title: 'Dashboard' },
    component: () => import('./views/Dashboard.vue')
  },
  {
    path: '/hosts',
    name: 'hosts',
    meta: { title: 'Hosts' },
    component: () => import('./views/Hosts.vue')
  },
  {
    path: '/nodes',
    name: 'nodes',
    meta: { title: 'Nodes' },
    component: () => import('./views/Nodes.vue')
  },
  {
    path: '/topology',
    name: 'topology',
    meta: { title: 'Topology' },
    component: () => import('./views/Topology.vue')
  },
  {
    path: '/blocks',
    name: 'blocks',
    meta: { title: 'Blocks' },
    component: () => import('./views/Blocks.vue')
  },
  {
    path: '/wallet',
    name: 'wallet',
    meta: { title: 'Wallet' },
    component: () => import('./views/Wallet.vue')
  }
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes
})

router.afterEach((to) => {
  if (typeof document !== 'undefined') {
    const pageTitle = typeof to.meta?.title === 'string' ? to.meta.title : 'Mission Control'
    document.title = `${pageTitle} — JorManager`
  }
})

export default router
