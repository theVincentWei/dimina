import { Buffer } from 'node:buffer'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import router from '../src/core/router.js'
import { createOffscreenCanvas } from '../src/api/core/ui/canvas/index.js'
import { resetMiniGameCanvas } from '../src/api/core/ui/canvas/canvas-node.js'
import { encodeOpsBinary } from '@dimina/common'

// [sdk-flush①] bufferSubData 5 参形态区间切片：只编码 args[3]/args[4] 区间元素，
// 重写为 3 参形态（GPU 语义等价）；越界/非法输入整批回退全量序列化。
describe('bufferSubData range slicing', () => {
	let originalInvoke
	const canvases = []
	beforeEach(() => {
		resetMiniGameCanvas()
		router.setInitId('buffersubdata-slice-page')
		originalInvoke = globalThis.DiminaServiceBridge.invoke
		globalThis.DiminaServiceBridge.canvasSyncSupported = true
		globalThis.DiminaServiceBridge.invoke = vi.fn(() => ({ contexts: {}, typedArrays: [] }))
		globalThis.DiminaServiceBridge.publish = vi.fn()
	})
	afterEach(() => {
		for (const canvas of canvases.splice(0)) canvas.dispose()
		delete globalThis.DiminaServiceBridge.canvasBinarySupported
		delete globalThis.DiminaServiceBridge.canvasSyncSupported
		delete globalThis.DiminaServiceBridge.encodeCanvasArrayBuffer
		globalThis.DiminaServiceBridge.invoke = originalInvoke
	})

	function create() {
		globalThis.DiminaServiceBridge.onMessage({ type: 'canvasCapabilities', body: {
			bridgeId: 'buffersubdata-slice-page', capabilities: { webgl: { supported: true } },
		} })
		const canvas = createOffscreenCanvas({ type: 'webgl' })
		canvases.push(canvas)
		return canvas.getContext('webgl')
	}

	function lastBufferSubDataArgs(gl) {
		gl.getError()
		const ops = globalThis.DiminaServiceBridge.invoke.mock.calls.at(-1)[0].body.params.operations
		return ops.find(op => op.method === 'bufferSubData').args
	}

	it('slices the 5-argument form to the requested element range and rewrites it as 3-argument', () => {
		const gl = create()
		const full = new Float32Array(16)
		for (let i = 0; i < full.length; i++) full[i] = i + 1
		gl.bufferSubData(gl.ARRAY_BUFFER, 64, full, 4, 8)
		const args = lastBufferSubDataArgs(gl)
		expect(args).toHaveLength(3)
		expect(args[0]).toBe(gl.ARRAY_BUFFER)
		expect(args[1]).toBe(64)
		expect(args[2].__canvasTypedArray).toBe('Float32Array')
		expect(args[2].data).toEqual([5, 6, 7, 8, 9, 10, 11, 12])
	})

	it('keeps Uint8Array element semantics (srcOffset/length are elements, not bytes)', () => {
		const gl = create()
		const full = new Uint8Array(32).fill(0)
		full.set([9, 8, 7, 6], 10)
		gl.bufferSubData(gl.ARRAY_BUFFER, 10, full, 10, 4)
		const args = lastBufferSubDataArgs(gl)
		expect(args).toHaveLength(3)
		expect(args[2].data).toEqual([9, 8, 7, 6])
	})

	it('slicing the exact full range is equivalent to the 3-argument form', () => {
		const gl = create()
		const full = new Float32Array(8).fill(3)
		gl.bufferSubData(gl.ARRAY_BUFFER, 0, full, 0, 8)
		const args = lastBufferSubDataArgs(gl)
		expect(args).toHaveLength(3)
		expect(args[2].data).toEqual(Array.from(full))
	})

	it('falls back to full serialization when length is zero', () => {
		const gl = create()
		const full = new Float32Array(8).fill(5)
		gl.bufferSubData(gl.ARRAY_BUFFER, 0, full, 2, 0)
		const args = lastBufferSubDataArgs(gl)
		expect(args).toHaveLength(5)
		expect(args[2].data).toEqual(Array.from(full))
	})

	it('falls back to full serialization when the range is out of bounds', () => {
		const gl = create()
		const full = new Float32Array(8).fill(5)
		gl.bufferSubData(gl.ARRAY_BUFFER, 0, full, 4, 8) // 4+8 > 8
		const args = lastBufferSubDataArgs(gl)
		expect(args).toHaveLength(5)
		expect(args[2].data).toEqual(Array.from(full))
	})

	it('falls back to full serialization on non-integer offsets', () => {
		const gl = create()
		const full = new Float32Array(8).fill(5)
		gl.bufferSubData(gl.ARRAY_BUFFER, 0, full, 1.5, 4)
		const args = lastBufferSubDataArgs(gl)
		expect(args).toHaveLength(5)
		expect(args[2].data).toEqual(Array.from(full))
	})

	it('falls back safely when srcData is not a typed array view', () => {
		const gl = create()
		gl.bufferSubData(gl.ARRAY_BUFFER, 0, { notAView: true }, 0, 4)
		const args = lastBufferSubDataArgs(gl)
		expect(args).toHaveLength(5)
		expect(args[2]).toEqual({ notAView: true })
	})

	it('sliced operations stay DOPS-encodable and compact-encodable', () => {
		const gl = create()
		const full = new Float32Array(64).fill(1)
		gl.bufferSubData(gl.ARRAY_BUFFER, 128, full, 8, 24)
		gl.getError()
		const ops = globalThis.DiminaServiceBridge.invoke.mock.calls.at(-1)[0].body.params.operations
		const op = ops.find(item => item.method === 'bufferSubData')
		// DOPS：切片后的 op 必须整批可编码（data 数组全兼容，不触发回退）
		expect(() => encodeOpsBinary([op])).not.toThrow()
		// compact：切片后 base64/data 描述符可 JSON 化且字节量随区间收缩
		const args = op.args
		expect(args[2].data).toHaveLength(24)
		expect(Buffer.from(JSON.stringify(args)).length).toBeLessThan(2048)
	})
})
