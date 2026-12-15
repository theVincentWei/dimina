import { invokeAPI } from '@/api/common'

export function createCameraContext() {
	return new CameraContext()
}

class CameraContext {
	takePhoto(data = {}) {
		return invokeAPI('takePhoto', data)
	}

	zoom(data = {}) {
		// data 原样透传：小程序可带 cameraId（多相机页面精确路由），缺省由容器
		// 绑定当前页第一个 camera（对齐微信 CameraContext 语义）。
		return invokeAPI('zoom', data)
	}

	startRecord(data = {}) {
		// Keep camera recording separate from the legacy voice startRecord API.
		return invokeAPI('startRecordCamera', data)
	}

	stopRecord(data = {}) {
		return invokeAPI('stopRecordCamera', data)
	}
}
