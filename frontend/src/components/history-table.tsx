import { ChevronDown } from 'lucide-react'
import { useId, useState } from 'react'

import { ReadingPanel } from '@/components/reading-panel'
import { Button } from '@/components/ui/button'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table'
import { formatMeasurementTime, formatReadingValue, qualityLabel } from '@/readings'
import type { HistoryResult, MeasurementDefinition } from '@/web-data'

export function HistoryTable({
  definition,
  chassis,
  results,
  page,
  onPageChange,
  collapsible = false,
  asOf,
}: {
  definition: MeasurementDefinition
  chassis: string
  results: HistoryResult
  page: number
  onPageChange: (page: number) => void
  collapsible?: boolean
  asOf?: number
}) {
  const [expanded, setExpanded] = useState(!collapsible)
  const [minHeight, setMinHeight] = useState(0)
  const contentId = useId()
  const visiblePage = Math.min(page, results.pages.length)
  const selectedPage = results.pages[visiblePage - 1]
  const count = `${results.total} ${results.total === 1 ? 'registro' : 'registros'}`

  function changePage(button: HTMLButtonElement, next: number) {
    if (next < 1 || next > results.pages.length) return
    // Leave enough space below the controls to avoid scroll clamping on a short last page.
    setMinHeight(Math.max(0, window.innerHeight - button.getBoundingClientRect().top))
    onPageChange(next)
  }

  return (
    <section aria-label="Registros históricos" className="grid min-w-0 gap-3">
      {collapsible ? (
        <Button type="button" variant="outline" aria-expanded={expanded} aria-controls={contentId}
          className="h-auto min-h-11 min-w-0 justify-between whitespace-normal sm:justify-self-start sm:gap-4"
          onClick={() => setExpanded(!expanded)}>
          {expanded ? 'Ocultar mediciones' : 'Mostrar mediciones'}
          <span className="text-muted-foreground tabular-nums">{count}</span>
          <ChevronDown aria-hidden="true" className={expanded ? 'rotate-180' : ''} />
        </Button>
      ) : <p role="status" className="text-sm text-muted-foreground">{count}</p>}
      <div id={contentId} hidden={!expanded} className="min-w-0" style={{ minHeight: results.pages.length > 1 ? minHeight : 0 }}>
        {expanded && results.pages.length > 1 && (
          <nav aria-label="Paginación de registros" className="mb-3 flex flex-wrap items-center justify-between gap-2">
            <Button
              type="button"
              variant="outline"
              className="min-h-11 aria-disabled:opacity-50"
              aria-disabled={visiblePage === 1}
              onClick={event => changePage(event.currentTarget, visiblePage - 1)}
            >
              Anterior
            </Button>
            <p role="status" className="text-center text-sm text-muted-foreground tabular-nums">
              Página {visiblePage} de {results.pages.length}
            </p>
            <Button
              type="button"
              variant="outline"
              className="min-h-11 aria-disabled:opacity-50"
              aria-disabled={visiblePage === results.pages.length}
              onClick={event => changePage(event.currentTarget, visiblePage + 1)}
            >
              Siguiente
            </Button>
          </nav>
        )}
        {expanded && (
          <Table>
            <TableHeader className="bg-muted">
              <TableRow>
                <TableHead scope="col" className="lg:w-[29%]">Medición</TableHead>
                <TableHead scope="col" className="lg:w-[18%]">Valor</TableHead>
                <TableHead scope="col">Detalle</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {selectedPage.items.map((reading) => (
                <TableRow key={reading.recordId} className="relative h-11 [&>td]:py-0">
                  <TableCell className="whitespace-normal tabular-nums">
                    <time dateTime={reading.occurredAt}>{formatMeasurementTime(reading.occurredAt, true)}</time>
                  </TableCell>
                  <TableCell className="whitespace-normal">
                    <span className="whitespace-nowrap tabular-nums">{formatReadingValue(reading)} {reading.unit}</span>
                    <span className="block text-xs text-muted-foreground sm:ml-3 sm:inline">{qualityLabel(reading.quality)}</span>
                  </TableCell>
                  <TableCell>
                    <ReadingPanel
                      chassis={chassis}
                      name={definition.name}
                      reading={reading}
                      asOf={asOf}
                      trigger={(
                        <Button
                          variant="link"
                          className="min-h-11 min-w-11 cursor-pointer px-0 after:absolute after:inset-0 focus-visible:after:ring-2 focus-visible:after:ring-ring focus-visible:after:ring-inset"
                        >
                          Ver<span className="sr-only"> lectura del {formatMeasurementTime(reading.occurredAt, true)}</span>
                        </Button>
                      )}
                    />
                  </TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        )}
      </div>
    </section>
  )
}
