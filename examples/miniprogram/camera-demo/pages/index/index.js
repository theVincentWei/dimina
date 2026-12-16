/**
 * <camera> 同层渲染验证页：预览 + zoom + takePhoto + dsh-objdetect attach 检测。
 * 真机验收清单：
 *   1) 进页出预览，bindinitdone 拿 maxZoom；
 *   2) zoom ±/滑条生效，res.zoom/maxZoom 与预期一致；
 *   3) 拍照出 difile:// 临时路径并渲染，尺寸与取景一致；
 *   4) attach 后检测流推帧（贴镜头的物体出框），detach 停流；
 *   5) 页面隐藏/返回后相机停止（bindstop），回前台自动恢复。
 */
const MODULE = 'dsh-objdetect'
const EVENT = 'dshObjDetect'
const STREAM_EVENT = 'dshObjDetectStream'
const CAMERA_ID = 'cam'

Page({
	data: {
		camReady: false,
		maxZoom: 4,
		zoom: 1,
		zoomText: '1.0x',
		status: '等待相机初始化…',
		photoPath: '',
		photoInfo: '',
		detecting: false,
		streamText: '未开启',
		detections: [],
		touchDebug: '',
	},

	onReady() {
		if (typeof wx.createCameraContext !== 'function') {
			this.setData({ status: '容器缺 createCameraContext，无法验证' })
			return
		}
		this._cameraCtx = wx.createCameraContext()
		// 诊断探针（吞区排查用，验证后随版本移除）：显示每次触摸的落点与
		// elementFromPoint 命中的元素，定位「按钮点击被触摸桥吞掉」的真相。
		if (typeof document !== 'undefined') {
			document.addEventListener(
				'touchstart',
				(e) => {
					const t = e.touches && e.touches[0]
					if (!t) return
					const el = document.elementFromPoint(t.clientX, t.clientY)
					const desc = el
						? el.tagName + '.' + String(el.className || '').slice(0, 40) +
							' native=' + (el.closest && el.closest('[data-dimina-native-id]') ? el.closest('[data-dimina-native-id]').dataset.diminaNativeId : 'no')
						: 'null'
					this.setData({ touchDebug: 'touch(' + Math.round(t.clientX) + ',' + Math.round(t.clientY) + ') -> ' + desc })
				},
				true,
			)
		}
	},

	onUnload() {
		this.stopDetect()
	},

	// ------------------------------------------------------------------
	// camera 组件事件
	// ------------------------------------------------------------------

	onCamInit(e) {
		const maxZoom = (e && e.detail && e.detail.maxZoom) || 4
		console.log('[camera-demo] initdone, maxZoom =', maxZoom)
		this.setData({ camReady: true, maxZoom, status: '相机就绪（maxZoom ' + maxZoom + '）' })
	},

	onCamError(e) {
		console.error('[camera-demo] error', JSON.stringify(e && e.detail))
		this.setData({ camReady: false, status: '相机错误：' + ((e && e.detail && e.detail.errMsg) || 'unknown') })
	},

	onCamStop() {
		console.log('[camera-demo] stop')
		this.setData({ status: '相机已停止（回前台自动恢复）' })
	},

	// ------------------------------------------------------------------
	// zoom
	// ------------------------------------------------------------------

	onZoomStep(e) {
		const delta = Number(e.currentTarget.dataset.delta) || 0
		this.applyZoom(this.data.zoom + delta)
	},

	onZoomSlide(e) {
		this.applyZoom(Number(e.detail.value) || 1)
	},

	applyZoom(requested) {
		if (!this._cameraCtx) return
		const clamped = Math.min(Math.max(requested, 1), this.data.maxZoom)
		const self = this
		this._cameraCtx.zoom({
			zoom: clamped,
			success(res) {
				const zoom = res && res.zoom ? res.zoom : clamped
				const maxZoom = res && res.maxZoom ? res.maxZoom : self.data.maxZoom
				self.setData({ zoom, zoomText: Number(zoom).toFixed(1) + 'x', maxZoom, status: 'zoom=' + Number(zoom).toFixed(1) + ' / max=' + Number(maxZoom).toFixed(1) })
			},
			fail(err) {
				self.setData({ status: 'zoom fail: ' + ((err && err.errMsg) || 'unknown') })
			},
		})
	},

	// ------------------------------------------------------------------
	// takePhoto
	// ------------------------------------------------------------------

	onTakePhoto() {
		if (!this._cameraCtx) return
		const self = this
		this._cameraCtx.takePhoto({
			quality: 'high',
			success(res) {
				console.log('[camera-demo] takePhoto success', JSON.stringify(res))
				self.setData({
					photoPath: res.tempImagePath,
					photoInfo: (res.width || '?') + ' x ' + (res.height || '?'),
					status: '拍照成功 ' + res.tempImagePath,
				})
			},
			fail(err) {
				self.setData({ status: 'takePhoto fail: ' + ((err && err.errMsg) || 'unknown') })
			},
		})
	},

	// ------------------------------------------------------------------
	// dsh-objdetect attach 检测
	// ------------------------------------------------------------------

	toggleDetect() {
		if (this.data.detecting) {
			this.stopDetect()
			return
		}
		const self = this
		this._detectOn = false
		wx.extBridge({
			module: MODULE,
			event: EVENT,
			data: { mode: 'attach', cameraId: CAMERA_ID, maxResults: 10, classify: true },
			success() {
				self.setData({ detecting: true, streamText: '已 attach，等待帧…', status: 'attach 成功，检测中' })
				self.subscribeStream()
			},
			fail(err) {
				self.setData({ status: 'attach fail: ' + ((err && err.errMsg) || 'unknown') })
			},
		})
	},

	subscribeStream() {
		if (this._detectOn) return
		this._detectOn = true
		const self = this
		wx.extOnBridge({
			module: MODULE,
			event: STREAM_EVENT,
			callBack(res) {
				const dets = (res && res.detections) || []
				self.setData({
					streamText: dets.length + ' 个物体 @ ' + (res && res.width ? res.width + 'x' + res.height : '?') + ' @ ' + new Date(res && res.ts || Date.now()).toLocaleTimeString(),
					detections: dets.map((d, i) => ({
						idx: i + 1,
						name: d.labelZh || d.label || '?',
						percent: Math.round((d.score || 0) * 100),
					})),
				})
			},
		})
	},

	stopDetect() {
		if (!this._detectOn) return
		this._detectOn = false
		wx.extOffBridge({ module: MODULE, event: STREAM_EVENT })
		wx.extBridge({
			module: MODULE,
			event: EVENT,
			data: { mode: 'detach', cameraId: CAMERA_ID },
		})
		this.setData({ detecting: false, streamText: '已停止', detections: [], status: '检测已停止' })
	},
})
