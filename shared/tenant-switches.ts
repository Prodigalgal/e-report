export function tenantSwitch(key: string) {
  switch (key) {
    case 'work-order.map-picker.enabled':
      return {
        label: '允许工单地图选点',
        hint: '开启后，报单人员可以点击地图或拖动标记。地址搜索、粘贴识别、手动坐标和设备定位始终可用。',
        on: '地图选点已开启',
        off: '地图选点已关闭',
      };
    case 'media.image-redaction.submission-enabled':
      return {
        label: '允许主体服务提交新的图片脱敏任务',
        hint: '关闭后，已提交给图像服务的任务继续处理。新图片先记录为待提交，不会暴露原图。',
        on: '允许提交新任务',
        off: '已停止提交新任务',
      };
    default:
      return null;
  }
}

export const switchEnabled = (value?: string | null) =>
  ['true', '1', 'yes'].includes(String(value ?? '').toLowerCase());
