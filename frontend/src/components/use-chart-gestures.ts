import { useRef, useState, type PointerEvent } from 'react'

import { fitWindow, scaleWindow } from '@/chart-window'
import type { Interval } from '@/web-data'

type Position = { x: number; y: number }
type Gesture = {
  start: Position
  moved: boolean
  window: Interval
  pinch?: { distance: number; center: number }
}

function separation([a, b]: Position[]) {
  return { distance: Math.max(1, Math.hypot(a.x - b.x, a.y - b.y)), center: (a.x + b.x) / 2 }
}

type Options = {
  bounds: Interval
  visible: Interval
  left: number
  width: number
  preview: (position?: Position) => void
  open: (position: Position) => void
  zoom: (range: Interval) => void
}

export function useChartGestures({ bounds, visible, left, width, preview, open, zoom }: Options) {
  const pointers = useRef(new Map<number, Position>())
  const gesture = useRef<Gesture | null>(null)
  const [drag, setDrag] = useState<{ x: number; width: number }>()
  const fraction = (x: number) => Math.max(0, Math.min(1, (x - left) / width))

  function locate(event: PointerEvent<SVGGElement>) {
    const matrix = event.currentTarget.getScreenCTM()!
    return new DOMPoint(event.clientX, event.clientY).matrixTransform(matrix.inverse())
  }

  function cancel() {
    pointers.current.clear()
    gesture.current = null
    setDrag(undefined)
    preview()
  }

  function down(event: PointerEvent<SVGGElement>) {
    if (event.button !== 0) return
    const position = locate(event)
    const contacts = pointers.current
    event.currentTarget.setPointerCapture(event.pointerId)
    contacts.set(event.pointerId, position)
    if (contacts.size === 1) {
      gesture.current = { start: position, moved: false, window: visible }
      preview(position)
    } else if (contacts.size === 2) {
      gesture.current = { start: position, moved: true, window: visible, pinch: separation([...contacts.values()]) }
      setDrag(undefined)
      preview()
    }
  }

  function move(event: PointerEvent<SVGGElement>) {
    const position = locate(event)
    const contacts = pointers.current
    const action = gesture.current
    if (!action) {
      if (event.pointerType !== 'touch') preview(position)
      return
    }
    if (!contacts.has(event.pointerId)) return
    contacts.set(event.pointerId, position)
    if (action.pinch) {
      if (contacts.size === 2) {
        const now = separation([...contacts.values()])
        zoom(scaleWindow(bounds, action.window, action.pinch.distance / now.distance,
          fraction(action.pinch.center), fraction(now.center)))
      }
      return
    }
    if (Math.hypot(position.x - action.start.x, position.y - action.start.y) >= 5) action.moved = true
    if (event.pointerType === 'mouse' && action.moved) {
      const x = left + fraction(position.x) * width
      setDrag({ x: Math.min(x, action.start.x), width: Math.abs(x - action.start.x) })
      preview()
    } else preview(position)
  }

  function up(event: PointerEvent<SVGGElement>) {
    const action = gesture.current
    if (!action || !pointers.current.delete(event.pointerId) || pointers.current.size) return
    gesture.current = null
    setDrag(undefined)
    if (action.pinch) return
    const position = locate(event)
    const dx = Math.abs(position.x - action.start.x)
    if (event.pointerType === 'mouse' && dx >= 5) {
      const { from, to } = action.window
      const time = (x: number) => from + fraction(x) * (to - from)
      zoom(fitWindow(bounds, { from: time(Math.min(action.start.x, position.x)), to: time(Math.max(action.start.x, position.x)) }))
    } else if (!action.moved && Math.hypot(dx, position.y - action.start.y) < 5) {
      open(position)
    } else if (event.pointerType !== 'mouse') preview(position)
  }

  return {
    drag,
    handlers: {
      onPointerDown: down, onPointerMove: move, onPointerUp: up, onPointerCancel: cancel,
      onLostPointerCapture: (event: PointerEvent<SVGGElement>) => {
        if (pointers.current.has(event.pointerId)) cancel()
      },
      onPointerLeave: (event: PointerEvent<SVGGElement>) => {
        if (!gesture.current && event.pointerType !== 'touch') preview()
      },
    },
  }
}
