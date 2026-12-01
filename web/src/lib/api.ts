/**
 * Portfolio OS - API Client & Type Definitions
 */
import type { components } from './api-types';

export type OpenApiSchemas = components['schemas'];
type RawRecord = Record<string, unknown>;

export interface DrawdownRungMetaDto {
  tier: string;
  drawdown_pct: number;
  liquid_target_pct: number;
  core_target_pct: number;
  liquid_deploy_fraction: number;
}

export interface IntraBucketRoutingMetaDto {
  remediate_on_passive_flow_only: boolean;
  primary_isin: string;
  primary_target_ratio: number;
  ratio_band: number;
}

export interface BucketPolicyMetaDto {
  target_pct: number;
  band_lower_pct: number;
  band_upper_pct: number;
  intra_bucket_routing?: IntraBucketRoutingMetaDto | null;
}

export interface PolicyMetaDto {
  version: string;
  liquid_hard_cap_pct: number;
  drawdown_hold_zone_min_pct: number;
  drawdown_hold_zone_max_pct: number;
  urgent_drawdown_threshold_pct: number;
  drawdown_rungs: DrawdownRungMetaDto[];
  buckets: Record<string, BucketPolicyMetaDto>;
}

export interface SnapshotDto {
  generated_at?: string;
  data_freshness_status?: string;
  portfolio_summary?: PortfolioSummaryDto;
  rebalance_plan?: RebalancePlanDto;
  networth_trend?: NetworthTrendDto;
  holdings?: HoldingDto[];
  sync_info?: SyncInfoDto;
  quiet_mode?: boolean;
  policy_meta?: PolicyMetaDto;
  is_offline_cache?: boolean;
}

export interface PortfolioSummaryDto {
  net_worth?: number;
  total_invested?: number;
  unrealized_gain?: number;
  unrealized_gain_pct?: number;
  xirr_percentage?: string;
  formatted_xirr?: string;
  unallocated_cash?: number;
  ltcg_exemption_used?: number;
  ltcg_exemption_remaining?: number;
  ltcg_exemption_limit?: number;
}

export interface HoldingDto {
  asset_id: string;
  isin: string;
  asset_name: string;
  bucket: string;
  current_units: number;
  current_nav: number;
  nav_date: string;
  current_value: number;
  cost_basis: number;
  unrealized_gain: number;
  unrealized_gain_pct: number;
  allocation_pct: number;
  exit_load_free_value?: number;
  exit_load_free_units?: number;
  locked_units?: number;
  expense_ratio?: number;
  lots?: LotDto[];
}

export interface LotDto {
  lot_id: string;
  acquisition_date: string;
  units: number;
  cost_nav: number;
  cost_basis: number;
  current_value: number;
  realized_or_unrealized_gain: number;
  tax_term: 'LONG_TERM' | 'SHORT_TERM';
  tax_classification?: string;
  is_grandfathered?: boolean;
  fmv_2018?: number;
  holding_period_days?: number;
  days_to_ltcg?: number;
  is_harvest_candidate?: boolean;
  estimated_tax_drag?: number;
}

export interface FundAllocationOrderDto {
  fund_id: string;
  fund_name: string;
  amount: number;
  current_pct?: number;
  post_pct?: number;
  pre_valuation?: number;
  post_valuation?: number;
}

export interface RebalanceOrderDto {
  fund_id: string;
  fund_name: string;
  lot_count?: number;
  total_proceeds: number;
  total_units?: number;
  total_realized_gain?: number;
  total_exemption_applied?: number;
  total_tax_amount?: number;
  tax_classification?: string;
  summary_label?: string;
}

export interface TaxSummaryDto {
  total_tax_estimate?: number;
  total_ltcg_exempt?: number;
  total_stcg_taxable?: number;
  exemption_headroom_before?: number;
  exemption_headroom_after?: number;
  statutory_exemption_cap?: number;
}

export interface RebalancePlanDto {
  plan_id?: string;
  plan_digest?: string;
  generated_at?: string;
  trigger?: {
    trigger_type: string;
    reason_code: string;
    reason_label: string;
    drawdown_context?: {
      current_drawdown_pct?: number;
      active_tier?: number;
      armed_tier?: number;
      rolling_high_value?: number | string;
      current_value?: number | string;
      deployment_rungs_pct?: number;
      arbitrage_total_value?: number | string;
      arbitrage_exit_load_free_value?: number | string;
      recommended_deployment_amount?: number | string;
      status?: string;
    };
  };
  summary?: {
    net_worth: number;
    total_invested: number;
    ltcg_exempt_gain?: number;
    stcg_taxable_gain?: number;
    projected_tax?: number;
  };
  orders?: RebalanceOrderDto[];
  buckets?: BucketAllocationDto[];
  lumpsum_allocations?: BucketAllocationDto[];
  buy_side?: {
    total_to_invest: number;
    is_manual_lumpsum: boolean;
    cash_overflow_inr?: number;
    buckets: BucketAllocationDto[];
  };
  sell_side?: {
    total_required: number;
    waterfall_tiers: OpenApiSchemas['WaterfallTierDto'][];
    orders?: RebalanceOrderDto[];
    tax_summary?: TaxSummaryDto;
  };
}

export interface BucketFundDto {
  fund_name: string;
  asset_name: string;
  name?: string;
  isin: string;
  asset_id: string;
  current_value: number;
  current_nav: number;
  total_units: number;
  invested_value: number;
  unrealized_gain: number;
  gain_pct: number;
  [key: string]: unknown;
}

export interface BucketAllocationDto {
  bucket: string;
  target_pct: number;
  current_pct: number;
  current_value?: number;
  post_pct?: number;
  post_rebalance_pct?: number;
  amount_allocated?: number;
  is_drifted?: boolean;
  funds?: BucketFundDto[];
  fund_breakdown?: FundAllocationOrderDto[];
}

export interface NetworthTrendDto {
  dates: string[];
  net_worth: number[];
  invested: number[];
}

export interface SyncInfoDto {
  status: string;
  drawdown_status?: string;
  last_sync_timestamp: string;
  stale_nav_count: number;
  ledger_hmac_verified: boolean;
}

export interface UpSetStockItem {
  stock_symbol: string;
  min_weight: number;
  total_weight: number;
}

export interface UpSetCombination {
  combination_key: string;
  participating_funds: string[];
  stock_count: number;
  total_overlap_weight: number;
  stocks: UpSetStockItem[];
}

export function getAuthToken(): string {
  if (typeof window === 'undefined') return '';
  const token = sessionStorage.getItem('API_AUTH_TOKEN') || localStorage.getItem('API_AUTH_TOKEN');
  if (token && token !== 'undefined' && token !== 'null' && token.trim() !== '') {
    return token.trim();
  }
  return '';
}

export function setAuthToken(token: string): void {
  if (typeof window !== 'undefined') {
    if (token && token.trim()) {
      sessionStorage.setItem('API_AUTH_TOKEN', token.trim());
      localStorage.setItem('API_AUTH_TOKEN', token.trim());
    } else {
      sessionStorage.removeItem('API_AUTH_TOKEN');
      localStorage.removeItem('API_AUTH_TOKEN');
    }
  }
}

export class ApiError extends Error {
  constructor(
    message: string,
    public readonly status: number,
  ) {
    super(message);
    this.name = 'ApiError';
  }
}

export async function fetchJson<T>(endpoint: string, options: RequestInit = {}): Promise<T> {
  const token = getAuthToken();
  const headers = new Headers(options.headers || {});
  if (token) {
    headers.set('X-Api-Auth-Token', token);
  }

  const url = endpoint.startsWith('http') ? endpoint : `/api/v1${endpoint.startsWith('/') ? '' : '/'}${endpoint}`;
  const resp = await fetch(url, { ...options, headers });

  if (resp.status === 401) {
    throw new ApiError('Unauthorized: Invalid or missing API_AUTH_TOKEN. Please update your token in settings.', 401);
  }

  if (!resp.ok) {
    let errMsg = `HTTP ${resp.status} ${resp.statusText}`;
    try {
      const errJson = await resp.json();
      if (errJson?.message) errMsg = errJson.message;
      else if (errJson?.error) errMsg = errJson.error;
    } catch {
      // ignore
    }
    throw new ApiError(errMsg, resp.status);
  }

  return resp.json() as Promise<T>;
}

const OFFLINE_CACHE_KEY = 'PORTFOLIO_OS_CACHED_SNAPSHOT';

interface RawSnapshotPayload {
  sync_info?: RawRecord;
  tax_lots?: RawRecord[];
  holdings?: RawRecord[];
  bucket_allocation?: RawRecord[];
  rebalance_plan?: RawRecord & {
    buy_side?: RawRecord & { buckets?: RawRecord[] };
    buySide?: RawRecord & { buckets?: RawRecord[] };
    sell_side?: RawRecord & { tax_summary?: RawRecord; orders?: RebalanceOrderDto[] };
    sellSide?: RawRecord & { taxSummary?: RawRecord; orders?: RebalanceOrderDto[] };
    trigger?: RawRecord;
    orders?: RebalanceOrderDto[];
    lumpsum_allocations?: BucketAllocationDto[];
  };
  net_worth_history?: RawRecord[];
  radar_signals?: OpenApiSchemas['RadarSignalDto'][];
  policy_meta?: PolicyMetaDto;
}

/**
 * Loads and normalizes complete portfolio data across Core Node endpoints.
 */
export async function loadDashboardData(): Promise<SnapshotDto> {
  let snapshotRes: RawSnapshotPayload | null = null;
  let isOfflineCache = false;
  try {
    snapshotRes = await fetchJson<RawSnapshotPayload>('/sync/snapshot');
    if (snapshotRes && typeof localStorage !== 'undefined') {
      try {
        localStorage.setItem(OFFLINE_CACHE_KEY, JSON.stringify(snapshotRes));
      } catch {
        // Ignore storage quota errors
      }
    }
  } catch (err) {
    if ((err instanceof ApiError && err.status === 401) || (err instanceof Error && err.message.startsWith('Unauthorized:'))) {
      throw err;
    }
    if (typeof localStorage !== 'undefined') {
      const cached = localStorage.getItem(OFFLINE_CACHE_KEY);
      if (cached) {
        try {
          snapshotRes = JSON.parse(cached);
          isOfflineCache = true;
        } catch {
          // Ignore malformed cache
        }
      }
    }
    if (!snapshotRes) {
      throw err;
    }
  }
  if (!snapshotRes) {
    throw new Error('Could not connect to Portfolio OS backend. Please check if portfolio-os-core is running.');
  }

  const syncInfo = (snapshotRes?.sync_info || {}) as RawRecord & {
    current_value?: number | string;
    total_invested?: number | string;
    unrealized_gain?: number | string;
    unrealized_gain_pct?: number | string;
    generated_at?: string;
    status?: string;
    drawdown_status?: string;
    last_sync_timestamp?: string;
    stale_nav_count?: number;
    ledger_hmac_verified?: boolean;
    xirr_percentage?: string;
    unallocated_cash?: number | string;
  };
  const currentNetWorth = Number(syncInfo.current_value) || 0;
  const totalInvested = Number(syncInfo.total_invested) || 0;
  const unrealizedGain = Number(syncInfo.unrealized_gain) || (currentNetWorth - totalInvested);
  const unrealizedGainPct = Number(syncInfo.unrealized_gain_pct) || (totalInvested > 0 ? (unrealizedGain / totalInvested) * 100 : 0);

  // Group tax lots by ISIN so each holding has its nested lots
  const rawTaxLots = snapshotRes?.tax_lots || [];
  const lotsByIsin: Record<string, RawRecord[]> = {};
  for (const lot of rawTaxLots) {
    const isin = String(lot.isin || lot.asset_id || '');
    if (isin) {
      if (!lotsByIsin[isin]) lotsByIsin[isin] = [];
      lotsByIsin[isin].push(lot);
    }
  }

  // Normalize holdings & lots
  const rawHoldings = snapshotRes?.holdings || [];
  const normalizedHoldings: HoldingDto[] = rawHoldings.map((h: RawRecord) => {
    const isin = String(h.isin || h.asset_id || '');
    const name = String(h.asset_name || h.fund_name || isin);
    const bucket = String(h.category || h.asset_bucket || 'EQUITY_CORE');
    const cVal = Number(h.current_value) || 0;
    const cBasis = Number(h.invested_value) || 0;
    const uGain = Number(h.unrealized_gain) || (cVal - cBasis);
    const uGainPct = Number(h.unrealized_gain_pct) || (cBasis > 0 ? (uGain / cBasis) * 100 : 0);
    const currentNav = Number(h.current_nav || 0);

    const holdingLots = (Array.isArray(h.lots) && h.lots.length > 0 ? h.lots : (lotsByIsin[isin] || [])) as RawRecord[];

    const lots: LotDto[] = holdingLots.map((l: RawRecord, idx: number) => {
      const u = Number(l.remaining_units ?? l.units ?? 0);
      const cNav = Number(l.cost_per_unit ?? l.cost_nav ?? 0);
      const basis = Number(l.total_cost_basis ?? l.cost_basis ?? (u * cNav));
      const val = Number(l.current_value ?? (currentNav > 0 ? u * currentNav : basis));
      const gain = Number(l.unrealized_gain ?? l.realized_or_unrealized_gain ?? (val - basis));
      const taxClass = typeof l.tax_classification === 'string' ? l.tax_classification : '';

      return {
        lot_id: String(l.lot_id || `${isin}-${l.buy_date || l.acquisition_date || idx}-${u}`),
        acquisition_date: String(l.acquisition_date || l.buy_date || ''),
        units: u,
        cost_nav: cNav,
        cost_basis: basis,
        current_value: val,
        realized_or_unrealized_gain: gain,
        tax_term: (l.is_ltcg || l.is_long_term || taxClass.includes('LTCG')) ? 'LONG_TERM' : 'SHORT_TERM',
        tax_classification: taxClass,
        is_grandfathered: Boolean(l.grandfathered_nav),
        fmv_2018: l.grandfathered_nav ? Number(l.grandfathered_nav) : undefined,
        holding_period_days: Number(l.holding_days ?? l.holding_period_days ?? 0),
        days_to_ltcg: Number(l.days_to_ltcg ?? 0),
        is_harvest_candidate: Boolean(l.is_harvest_candidate),
        estimated_tax_drag: Number(l.estimated_tax_drag ?? 0)
      };
    });

    return {
      asset_id: isin,
      isin: isin,
      asset_name: name,
      bucket: bucket,
      current_units: Number(h.total_units || 0),
      current_nav: currentNav || lots[0]?.cost_nav || 0,
      nav_date: String(h.nav_date || syncInfo.generated_at?.split('T')?.[0] || '2026-10-24'),
      current_value: cVal,
      cost_basis: cBasis,
      unrealized_gain: uGain,
      unrealized_gain_pct: uGainPct,
      allocation_pct: Number(h.allocation_pct || (currentNetWorth > 0 ? (cVal / currentNetWorth) * 100 : 0)),
      exit_load_free_value: h.exit_load_free_value !== undefined ? Number(h.exit_load_free_value) : cVal,
      exit_load_free_units: h.exit_load_free_units !== undefined ? Number(h.exit_load_free_units) : Number(h.total_units || 0),
      locked_units: Number(h.locked_units || 0),
      expense_ratio: h.expense_ratio !== undefined ? Number(h.expense_ratio) : undefined,
      lots: lots
    };
  });

  // Normalize buckets
  const rawBuckets = snapshotRes?.bucket_allocation || [];
  const normalizedBuckets: BucketAllocationDto[] = rawBuckets.map((b: RawRecord) => {
    const rawBucketName = String(b.bucket || '');
    const rawFunds = Array.isArray(b.funds) ? (b.funds as RawRecord[]) : [];
    let funds: BucketFundDto[] = rawFunds.map((f: RawRecord) => ({
      ...f,
      fund_name: String(f.fund_name || f.asset_name || f.name || f.isin || ''),
      asset_name: String(f.fund_name || f.asset_name || f.name || f.isin || ''),
      isin: String(f.isin || f.asset_id || ''),
      asset_id: String(f.asset_id || f.isin || ''),
      current_value: Number(f.current_value || f.value || 0),
      current_nav: Number(f.current_nav || f.nav || 0),
      total_units: Number(f.total_units || f.units || 0),
      invested_value: Number(f.invested_value || f.cost_basis || 0),
      unrealized_gain: Number(f.unrealized_gain || 0),
      gain_pct: Number(f.gain_pct || 0)
    }));

    // If backend did not provide nested funds for this bucket, match from normalizedHoldings
    if (funds.length === 0) {
      const matchingHoldings = normalizedHoldings.filter(h => {
        const hBucket = (h.bucket || '').toUpperCase();
        const bName = rawBucketName.toUpperCase();
        return hBucket === bName || 
          (bName === 'GOLD_SILVER' && (hBucket.includes('GOLD') || hBucket.includes('SILVER'))) ||
          (bName === 'LIQUID_BUFFER' && (hBucket.includes('LIQUID') || hBucket.includes('ARBITRAGE'))) ||
          (bName === 'EQUITY_CORE' && hBucket.includes('CORE')) ||
          (bName === 'EQUITY_SATELLITE' && hBucket.includes('SATELLITE')) ||
          (bName === 'LEGACY_HOLDINGS' && hBucket.includes('LEGACY'));
      });

      funds = matchingHoldings.map(h => ({
        fund_name: h.asset_name,
        asset_name: h.asset_name,
        isin: h.isin,
        asset_id: h.asset_id,
        current_value: h.current_value,
        current_nav: h.current_nav,
        total_units: h.current_units,
        invested_value: h.cost_basis,
        unrealized_gain: h.unrealized_gain,
        gain_pct: h.unrealized_gain_pct,
        lots: h.lots
      }));
    }

    return {
      bucket: rawBucketName,
      target_pct: Number(b.target_pct || 0),
      current_pct: Number(b.current_pct || 0),
      current_value: Number(b.current_value || 0),
      is_drifted: Boolean(b.is_drifted),
      funds: funds
    };
  });

  // Rebalance plan with normalized buy-side buckets & fund breakdowns
  const rawBuyBuckets = snapshotRes?.rebalance_plan?.buy_side?.buckets || [];
  const normalizedBuyBuckets: BucketAllocationDto[] = rawBuyBuckets.length > 0
    ? rawBuyBuckets.map((b: RawRecord) => ({
        bucket: String(b.bucket || ''),
        target_pct: Number(b.target_pct || 0),
        current_pct: Number(b.current_pct || 0),
        post_pct: Number(b.post_rebalance_pct ?? b.post_pct ?? b.target_pct ?? 0),
        amount_allocated: Number(b.amount_allocated || 0),
        fund_breakdown: (Array.isArray(b.fund_breakdown) ? (b.fund_breakdown as RawRecord[]) : []).map((f: RawRecord) => ({
          fund_id: String(f.fund_id || f.isin || ''),
          fund_name: String(f.fund_name || f.name || ''),
          amount: Number(f.amount || 0),
          current_pct: Number(f.current_pct || 0),
          post_pct: Number(f.post_pct || 0),
          pre_valuation: Number(f.pre_valuation || 0),
          post_valuation: Number(f.post_valuation || 0)
        }))
      }))
    : normalizedBuckets;

  const rawPlan = (snapshotRes?.rebalance_plan || {}) as NonNullable<RawSnapshotPayload['rebalance_plan']>;
  const rawTaxSummary = (rawPlan?.sell_side?.tax_summary || rawPlan?.sellSide?.taxSummary || {}) as RawRecord;
  const rawTrigger = (rawPlan?.trigger || {}) as RawRecord;
  const rawSellOrders = rawPlan.orders || rawPlan?.sell_side?.orders || rawPlan?.sellSide?.orders || [];
  const rebalancePlan: RebalancePlanDto = {
    ...(rawPlan as unknown as Partial<RebalancePlanDto>),
    plan_id: String(rawPlan.plan_id || rawPlan.planId || ''),
    plan_digest: String(rawPlan.plan_digest || rawPlan.planDigest || ''),
    trigger: {
      ...(rawTrigger as unknown as Partial<RebalancePlanDto['trigger']>),
      trigger_type: String(rawTrigger.trigger_type || rawTrigger.type || 'SCHEDULED'),
      reason_code: String(rawTrigger.reason_code || rawTrigger.reasonCode || 'IN_BAND'),
      reason_label: String(rawTrigger.reason_label || rawTrigger.reasonLabel || 'All Buckets Within Target Bands')
    },
    summary: {
      net_worth: currentNetWorth,
      total_invested: totalInvested,
      ltcg_exempt_gain: Number(rawTaxSummary.total_ltcg_exempt ?? rawTaxSummary.totalLtcgExempt ?? 0),
      stcg_taxable_gain: Number(rawTaxSummary.total_stcg_taxable ?? rawTaxSummary.totalStcgTaxable ?? 0),
      projected_tax: Number(rawTaxSummary.total_tax_estimate ?? rawTaxSummary.totalTaxEstimate ?? 0),
    },
    orders: rawSellOrders,
    buckets: normalizedBuckets,
    lumpsum_allocations: rawPlan.lumpsum_allocations || ((rawPlan?.buy_side?.buckets || rawPlan?.buySide?.buckets || []) as unknown as BucketAllocationDto[]),
    buy_side: rawPlan?.buy_side ? {
      total_to_invest: Number(rawPlan.buy_side.total_to_invest ?? 0),
      is_manual_lumpsum: Boolean(rawPlan.buy_side.is_manual_lumpsum),
      cash_overflow_inr: Number(rawPlan.buy_side.cash_overflow_inr ?? rawPlan.buy_side.cashOverflowInr ?? 0),
      buckets: normalizedBuyBuckets
    } : undefined,
    sell_side: rawPlan?.sell_side ? {
      total_required: Number(rawPlan.sell_side.total_required ?? 0),
      waterfall_tiers: (Array.isArray(rawPlan.sell_side.waterfall_tiers) ? rawPlan.sell_side.waterfall_tiers : []) as OpenApiSchemas['WaterfallTierDto'][],
      orders: rawSellOrders,
      tax_summary: {
        total_tax_estimate: Number(rawTaxSummary.total_tax_estimate ?? rawTaxSummary.totalTaxEstimate ?? 0),
        total_ltcg_exempt: Number(rawTaxSummary.total_ltcg_exempt ?? rawTaxSummary.totalLtcgExempt ?? 0),
        total_stcg_taxable: Number(rawTaxSummary.total_stcg_taxable ?? rawTaxSummary.totalStcgTaxable ?? 0),
        exemption_headroom_before: Number(rawTaxSummary.exemption_headroom_before ?? rawTaxSummary.exemptionHeadroomBefore ?? 0),
        exemption_headroom_after: Number(rawTaxSummary.exemption_headroom_after ?? rawTaxSummary.exemptionHeadroomAfter ?? 0),
        statutory_exemption_cap: Number(rawTaxSummary.statutory_exemption_cap ?? rawTaxSummary.statutoryExemptionCap ?? 125000)
      }
    } : undefined
  };

  // Trend data from unified snapshot
  const history = snapshotRes?.net_worth_history || [];
  const trendDates = history.length > 0 ? history.map((p: RawRecord) => String(p.date ?? '')) : [syncInfo.generated_at?.split('T')?.[0] || '2026-10-24'];
  const trendValues = history.length > 0 ? history.map((p: RawRecord) => Number(p.valuation ?? 0)) : [currentNetWorth];
  const trendInvested = history.length > 0 ? history.map((p: RawRecord) => Number(p.invested ?? 0)) : [totalInvested];

  return {
    generated_at: syncInfo.generated_at || new Date().toISOString(),
    data_freshness_status: syncInfo.status || 'HEALTHY',
    portfolio_summary: {
      net_worth: currentNetWorth,
      total_invested: totalInvested,
      unrealized_gain: unrealizedGain,
      unrealized_gain_pct: unrealizedGainPct,
      xirr_percentage: syncInfo.xirr_percentage || '—',
      formatted_xirr: syncInfo.xirr_percentage || '—',
      unallocated_cash: Number(syncInfo.unallocated_cash || 0),
      ltcg_exemption_remaining: Number(syncInfo.ltcg_exemption_remaining ?? 0),
      ltcg_exemption_used: Number(syncInfo.ltcg_exemption_used ?? 0),
      ltcg_exemption_limit: 125000
    },
    rebalance_plan: rebalancePlan,
    networth_trend: {
      dates: trendDates,
      net_worth: trendValues,
      invested: trendInvested
    },
    holdings: normalizedHoldings,
    sync_info: {
      status: syncInfo.status || 'HEALTHY',
      last_sync_timestamp: syncInfo.generated_at || '',
      stale_nav_count: Number(syncInfo.stale_nav_count || 0),
      ledger_hmac_verified: Boolean(syncInfo.ledger_hmac_verified)
    },
    quiet_mode: Boolean(syncInfo.quiet_mode),
    policy_meta: snapshotRes?.policy_meta || undefined,
    is_offline_cache: isOfflineCache
  };
}

export async function confirmRebalanceExecution(
  planId: string,
  digest: string,
  trigger?: string
): Promise<{ status: 'OK'; plan: RebalancePlanDto } | { status: 'CONFLICT' }> {
  const token = getAuthToken();
  const headers = new Headers({ 'Content-Type': 'application/json' });
  if (token) headers.set('X-Api-Auth-Token', token);

  const resp = await fetch('/api/v1/sync/rebalance/confirm-execution', {
    method: 'POST',
    headers,
    body: JSON.stringify({ planId, digest, trigger })
  });

  if (resp.status === 409) {
    return { status: 'CONFLICT' };
  }
  if (resp.status === 401) {
    throw new Error('Unauthorized: Invalid or missing API_AUTH_TOKEN.');
  }
  if (!resp.ok) {
    throw new Error(`Confirm execution failed (${resp.status} ${resp.statusText})`);
  }
  const plan = (await resp.json()) as RebalancePlanDto;
  return { status: 'OK', plan };
}

export interface ReconciliationAssetResult {
  assetId: string;
  isMatched: boolean;
  calculatedUnits: number;
  declaredUnits: number;
  delta: number;
}

export interface BackupStatusDto {
  status: string;
  lastBackupAt: string | null;
  latestFile: string | null;
  backupCount: number;
  encrypted: boolean;
}

export async function fetchBackupStatus(): Promise<BackupStatusDto> {
  return fetchJson<BackupStatusDto>('/backup/status');
}

export interface LossCarryForwardEntry {
  fy: string;
  stclBroughtForward: number;
  ltclBroughtForward: number;
  updatedAt: string;
}

export async function fetchLossCarryForwards(): Promise<LossCarryForwardEntry[]> {
  return fetchJson<LossCarryForwardEntry[]>('/tax/loss-carry-forward');
}

export async function saveLossCarryForward(
  fy: string,
  stclBroughtForward: number,
  ltclBroughtForward: number,
): Promise<LossCarryForwardEntry> {
  return fetchJson<LossCarryForwardEntry>('/tax/loss-carry-forward', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fy, stclBroughtForward, ltclBroughtForward }),
  });
}

export interface PendingRebalanceOrder {
  orderId: string;
  planId: string;
  assetId: string;
  assetName: string;
  side: 'BUY' | 'SELL' | string;
  expectedAmountInr: number;
  status: string;
  createdAt: string;
  settledAt: string | null;
  settledUnits: number | null;
  settledNav: number | null;
}

export async function fetchPendingOrders(includeSettled = false): Promise<PendingRebalanceOrder[]> {
  return fetchJson<PendingRebalanceOrder[]>(`/sync/orders/pending?includeSettled=${includeSettled}`);
}

export async function reconcilePendingOrder(
  orderId: string,
  settledUnits?: number,
  settledNav?: number,
): Promise<{ status: string; orderId: string }> {
  return fetchJson<{ status: string; orderId: string }>(`/sync/orders/${encodeURIComponent(orderId)}/reconcile`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ settledUnits: settledUnits ?? null, settledNav: settledNav ?? null }),
  });
}

export interface ManualEventPayload {
  assetId: string;
  assetName?: string;
  isin?: string;
  folioNo?: string;
  eventType: 'ACQUISITION' | 'DISPOSAL' | 'BONUS' | 'SPLIT';
  eventDate: string;
  units: number;
  pricePerUnit: number;
  grossAmount?: number;
}

export async function submitManualEvent(payload: ManualEventPayload): Promise<{ status: string; eventId: string }> {
  return fetchJson<{ status: string; eventId: string }>('/statements/manual-event', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export async function saveFmv2018(isin: string, fmv: number): Promise<{ status: string; isin: string; fmv: number }> {
  return fetchJson<{ status: string; isin: string; fmv: number }>('/statements/fmv-2018', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ isin, fmv }),
  });
}

export interface BenchmarkSeriesDto {
  status: string;
  benchmark_id: string;
  dates: string[];
  levels: number[];
}

export async function fetchBenchmarkSeries(id = 'NIFTY_500_TRI'): Promise<BenchmarkSeriesDto> {
  return fetchJson<BenchmarkSeriesDto>(`/analytics/benchmark-series?id=${encodeURIComponent(id)}`);
}

export interface FireProfileScenario {
  id: string;
  label: string;
  monthly_expense_today: number;
  active: boolean;
}

export interface FireProfileDto {
  swr_percent: number;
  monthly_contribution: number;
  real_return_rate_pct: number;
  target_retirement_age: number;
  scenarios: FireProfileScenario[];
}

export async function fetchFireProfile(): Promise<FireProfileDto> {
  return fetchJson<FireProfileDto>('/fire/profile');
}

export async function updateFireProfile(payload: {
  activeScenarioId?: string;
  swrPercent?: number;
  monthlyContribution?: number;
  realReturnRatePct?: number;
}): Promise<Record<string, unknown>> {
  return fetchJson<Record<string, unknown>>('/fire/profile', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export interface CombinedBenchmarkAnalyticsDto {
  status: string;
  benchmark_name: string;
  sample_days: number;
  is_provisional: boolean;
  sample_status: string;
  data_source_label: string;
  risk_free_rate_pct: number;
  portfolio_cagr_pct: number;
  benchmark_cagr_pct: number;
  portfolio_vol_pct: number;
  benchmark_vol_pct: number;
  alpha_pct: number;
  beta: number;
  sharpe_ratio: number;
  tracking_error_pct: number;
  outperformance_pct: number;
  information_ratio: number;
  dates?: string[];
  portfolio_cumulative?: number[];
  benchmark_cumulative?: number[];
}


