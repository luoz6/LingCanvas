import type { RoutingPolicy, RoutingSelection } from '@/types/api'

export const routingLabels: Record<RoutingPolicy, string> = {
  FIXED: '固定渠道',
  AUTO: '自动',
  FAST: '速度优先',
  ECONOMY: '成本优先'
}

export function availableRoutingPolicy(strategies: RoutingPolicy[] | undefined, preferred: RoutingPolicy): RoutingPolicy {
  return strategies?.includes(preferred) ? preferred : strategies?.[0] ?? 'FIXED'
}

export function routingSelection(
  capability: { strategies?: RoutingPolicy[]; capabilityVersion?: string } | undefined,
  preferred: RoutingPolicy
): RoutingSelection {
  if (!capability?.capabilityVersion || !capability.strategies?.some(policy => policy !== 'FIXED')) return {}
  return {
    routingPolicy: availableRoutingPolicy(capability.strategies, preferred),
    capabilityVersion: capability.capabilityVersion
  }
}
