import { useCallback, type ReactNode } from 'react'
import { Navigate, useMatch, useNavigate } from 'react-router'

import { AppLayout } from '@/components/app-layout'
import { LoadingStatus, QueryError } from '@/components/query-feedback'
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert'
import { Button } from '@/components/ui/button'
import { managementData } from '@/management-data'
import { useQuery } from '@/use-query'
import { AccessCheck, useWebAccess } from '@/use-web-access'
import { AccessView } from '@/views/access-view'
import { MachineCatalogView } from '@/views/machine-catalog-view'
import { MachineList } from '@/views/machines-view'
import { WorkspaceBoundary } from '@/workspace-context'
import type { Machine, MachineSummary } from '@/web-data'

type Catalog = { machines: MachineSummary[] } | { machine: Machine }

export function ManagementApp() {
  const navigate = useNavigate()
  const atAccess = Boolean(useMatch('/'))
  const atList = Boolean(useMatch('/maquinas'))
  const detail = useMatch('/maquinas/:chassis')
  const history = useMatch('/maquinas/:chassis/historico/:workSessionId?')
  const chassis = detail?.params.chassis ?? history?.params.chassis
  const { state, login, logout, expire, ready, retry, sameAccount } = useWebAccess()
  const { phase, identity } = state
  const active = phase === 'active'
  const canClose = active || phase === 'denied' || phase === 'closing' || phase === 'paused' || phase === 'close-failed' ||
    (phase === 'unavailable' && Boolean(identity))

  let content: ReactNode
  if (phase === 'checking' || phase === 'closing') {
    content = <LoadingStatus>{phase === 'closing' ? 'Cerrando sesión…' : 'Comprobando sesión…'}</LoadingStatus>
  } else if (phase === 'close-failed' || phase === 'unavailable' || phase === 'paused') {
    const closing = phase === 'close-failed'
    content = (
      <Alert variant={phase === 'paused' ? 'default' : 'destructive'}>
        <AlertTitle>{closing ? 'No se pudo cerrar la sesión' :
          phase === 'paused' ? 'Sesión en pausa' : 'No se pudo comprobar la sesión'}</AlertTitle>
        <AlertDescription>
          <Button variant="outline" className="mt-1 min-h-11" onClick={closing ? logout : retry}>
            {phase === 'paused' ? 'Reanudar sesión' : 'Reintentar'}
          </Button>
        </AlertDescription>
      </Alert>
    )
  } else if (!active) {
    content = (
      <>
        {phase === 'denied' && <Alert variant="destructive"><AlertTitle>Acceso denegado</AlertTitle></Alert>}
        <AccessView signIn={login} allowRemember onSuccess={() => {
          if (!identity || !sameAccount(identity)) void navigate('/maquinas', { replace: true })
        }}
          expired={phase === 'expired'} signedOut={phase === 'closed'} />
      </>
    )
  } else if (atAccess || (!atList && !chassis)) {
    content = <Navigate to="/maquinas" replace />
  } else {
    content = <AuthorizedCatalog chassis={chassis} onExpire={expire} />
  }

  return (
    <AppLayout onSignOut={canClose ? logout : undefined} signingOut={phase === 'closing'}>
      {state.warning && <Alert role="status" className="mb-4">
        <AlertTitle>Tu sesión vence en 5 minutos o menos.</AlertTitle>
        <AlertDescription>Vas a tener que ingresar nuevamente para continuar.</AlertDescription>
      </Alert>}
      {state.offline && <Alert role="status" className="mb-4">
        <AlertTitle>No se pudo renovar la sesión. Se volverá a intentar.</AlertTitle>
      </Alert>}
      <AccessCheck value={ready}>
        <WorkspaceBoundary identity={identity} chassis={chassis} active={active}>{content}</WorkspaceBoundary>
      </AccessCheck>
    </AppLayout>
  )
}

function AuthorizedCatalog({ chassis, onExpire }: { chassis?: string; onExpire: () => void }) {
  const load = useCallback(async (signal: AbortSignal): Promise<Catalog> => (
    chassis === undefined
      ? { machines: await managementData.machines(signal) }
      : { machine: await managementData.machine(chassis, signal) }
  ), [chassis])
  const { state, retry } = useQuery(load)
  if (state.status === 'loading') return (
    <LoadingStatus>{chassis ? 'Cargando máquina…' : 'Cargando máquinas…'}</LoadingStatus>
  )
  if (state.status === 'error') return <QueryError error={state.error} onRetry={retry} onExpire={onExpire} />
  if ('machines' in state.data) return (
    <MachineList state={{ status: 'success', data: state.data.machines }} onRetry={retry} onExpire={onExpire}
      description="Selecciona una máquina para consultar su ficha." />
  )
  return <MachineCatalogView key={chassis} machine={state.data.machine} onExpire={onExpire} />
}
