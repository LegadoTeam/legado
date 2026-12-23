import { defineStore } from 'pinia'

export const useConnectionStore = defineStore('connection', {
  state: () => {
    return {
      connectStatus: '正在连接后端服务器……',
      connectType: 'primary' as 'primary' | 'success' | 'danger',
    }
  },
  actions: {
    setConnectStatus(connectStatus: string) {
      this.connectStatus = connectStatus
    },
    setConnectType(connectType: 'primary' | 'success' | 'danger') {
      this.connectType = connectType
    },
  },
})
