<script lang="ts">
  import { AlertTriangle, CheckCircle2, X, Upload } from '@lucide/svelte';
  import type { ReconciliationAssetResult } from '../api';

  interface Props {
    open?: boolean;
    message?: string;
    assetResults?: ReconciliationAssetResult[];
    onclose?: () => void;
    onretryupload?: () => void;
  }

  let {
    open = false,
    message = '',
    assetResults = [],
    onclose,
    onretryupload
  }: Props = $props();

  let mismatchesOnly = $state(true);

  const sortedResults = $derived.by(() => {
    const list = [...assetResults].sort((a, b) => {
      if (a.isMatched !== b.isMatched) return a.isMatched ? 1 : -1;
      return Math.abs(b.delta) - Math.abs(a.delta);
    });
    return mismatchesOnly ? list.filter((r) => !r.isMatched) : list;
  });

  const mismatchCount = $derived(assetResults.filter((r) => !r.isMatched).length);

  function fmtUnits(val: number): string {
    if (!Number.isFinite(val)) return '—';
    return val.toLocaleString('en-IN', { minimumFractionDigits: 3, maximumFractionDigits: 4 });
  }
</script>

{#if open}
  <div
    id="reconciliationDiffModal"
    class="modal-backdrop"
    role="presentation"
    onclick={onclose}
    onkeydown={(e) => { if (e.key === 'Escape') onclose?.(); }}
  >
    <div
      class="recon-modal-card"
      role="dialog"
      aria-modal="true"
      aria-labelledby="recon-modal-title"
      tabindex="-1"
      onclick={(e) => e.stopPropagation()}
    >
      <div class="recon-header">
        <div class="recon-title-row">
          <AlertTriangle size={18} class="recon-warn-icon" />
          <div>
            <h3 id="recon-modal-title" class="recon-title">Reconciliation Gate Mismatch (422)</h3>
            <p class="recon-subtitle">
              {mismatchCount} scheme{mismatchCount === 1 ? '' : 's'} diverged between CAS closing units and FIFO ledger.
            </p>
          </div>
        </div>
        <button type="button" class="recon-close" onclick={onclose} aria-label="Close dialog">
          <X size={16} />
        </button>
      </div>

      {#if message}
        <div class="recon-msg mono">{message}</div>
      {/if}

      <div class="recon-toolbar">
        <label class="recon-toggle">
          <input type="checkbox" bind:checked={mismatchesOnly} />
          <span>Show mismatches only ({mismatchCount}/{assetResults.length})</span>
        </label>
      </div>

      <div class="recon-table-wrap">
        <table class="recon-table">
          <thead>
            <tr>
              <th>ISIN / Asset ID</th>
              <th class="num">Ledger Units</th>
              <th class="num">CAS Declared</th>
              <th class="num">Delta</th>
              <th>Status</th>
            </tr>
          </thead>
          <tbody>
            {#each sortedResults as row (row.assetId)}
              <tr class:row-mismatch={!row.isMatched}>
                <td class="mono">{row.assetId}</td>
                <td class="num mono">{fmtUnits(Number(row.calculatedUnits))}</td>
                <td class="num mono">{fmtUnits(Number(row.declaredUnits))}</td>
                <td class="num mono" class:delta-bad={!row.isMatched}>{fmtUnits(Number(row.delta))}</td>
                <td>
                  {#if row.isMatched}
                    <span class="badge-ok"><CheckCircle2 size={12} /> Matched</span>
                  {:else}
                    <span class="badge-bad">Mismatch</span>
                  {/if}
                </td>
              </tr>
            {:else}
              <tr>
                <td colspan="5" class="empty-cell">No rows match the current filter.</td>
              </tr>
            {/each}
          </tbody>
        </table>
      </div>

      <div class="recon-footer">
        <button type="button" class="btn-secondary" onclick={onclose}>Dismiss</button>
        {#if onretryupload}
          <button
            type="button"
            class="btn-primary"
            onclick={() => {
              onclose?.();
              onretryupload?.();
            }}
          >
            <Upload size={14} />
            <span>Upload Corrected CAS</span>
          </button>
        {/if}
      </div>
    </div>
  </div>
{/if}

<style>
  .modal-backdrop {
    position: fixed;
    inset: 0;
    z-index: var(--z-modal, 400);
    background: rgba(0, 0, 0, 0.72);
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 1rem;
  }

  .recon-modal-card {
    width: min(760px, 100%);
    max-height: 85vh;
    display: flex;
    flex-direction: column;
    background: var(--bg-surface);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-md);
    overflow: hidden;
  }

  .recon-header {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 1rem;
    padding: 1rem 1.25rem;
    border-bottom: 1px solid var(--border-hair);
  }

  .recon-title-row {
    display: flex;
    align-items: flex-start;
    gap: 0.75rem;
  }

  .recon-title-row :global(.recon-warn-icon) {
    color: var(--state-danger);
    margin-top: 2px;
    flex-shrink: 0;
  }

  .recon-title {
    margin: 0;
    font-size: 1rem;
    font-weight: 600;
    color: var(--ink-primary);
  }

  .recon-subtitle {
    margin: 0.2rem 0 0;
    font-size: 0.82rem;
    color: var(--ink-muted);
  }

  .recon-close {
    background: transparent;
    border: 1px solid var(--border-hair);
    color: var(--ink-muted);
    border-radius: var(--radius-sm);
    padding: 0.3rem;
    cursor: pointer;
  }

  .recon-msg {
    margin: 0.75rem 1.25rem 0;
    padding: 0.6rem 0.8rem;
    font-size: 0.78rem;
    background: var(--state-danger-soft);
    border: 1px solid var(--state-danger);
    color: var(--state-danger);
    border-radius: var(--radius-sm);
  }

  .recon-toolbar {
    padding: 0.75rem 1.25rem 0.5rem;
    display: flex;
    align-items: center;
    justify-content: space-between;
  }

  .recon-toggle {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    font-size: 0.82rem;
    color: var(--ink-secondary);
    cursor: pointer;
  }

  .recon-table-wrap {
    overflow: auto;
    padding: 0 1.25rem 0.75rem;
  }

  .recon-table {
    width: 100%;
    border-collapse: collapse;
    font-size: 0.82rem;
  }

  .recon-table th {
    text-align: left;
    padding: 0.55rem 0.6rem;
    border-bottom: 1px solid var(--border-strong);
    color: var(--ink-muted);
    font-weight: 600;
  }

  .recon-table td {
    padding: 0.55rem 0.6rem;
    border-bottom: 1px solid var(--border-hair);
    color: var(--ink-primary);
  }

  .recon-table th.num,
  .recon-table td.num {
    text-align: right;
  }

  .row-mismatch {
    background: color-mix(in oklab, var(--state-danger-soft) 45%, transparent);
  }

  .delta-bad {
    color: var(--state-danger);
    font-weight: 600;
  }

  .badge-ok {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    color: var(--state-ok);
    font-size: 0.75rem;
    font-weight: 600;
  }

  .badge-bad {
    display: inline-flex;
    align-items: center;
    color: var(--state-danger);
    font-size: 0.75rem;
    font-weight: 600;
  }

  .empty-cell {
    text-align: center;
    color: var(--ink-muted);
    padding: 1.5rem;
  }

  .recon-footer {
    display: flex;
    justify-content: flex-end;
    gap: 0.6rem;
    padding: 0.85rem 1.25rem;
    border-top: 1px solid var(--border-hair);
  }

  .btn-secondary {
    background: transparent;
    border: 1px solid var(--border-strong);
    color: var(--ink-secondary);
    padding: 0.45rem 0.9rem;
    border-radius: var(--radius-sm);
    cursor: pointer;
  }

  .btn-primary {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    background: var(--state-action);
    border: none;
    color: #0b0e14;
    font-weight: 600;
    padding: 0.45rem 0.95rem;
    border-radius: var(--radius-sm);
    cursor: pointer;
  }
</style>
