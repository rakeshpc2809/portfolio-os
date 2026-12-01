<script lang="ts">
  import { X } from '@lucide/svelte';
  import {
    fetchLossCarryForwards,
    saveFmv2018,
    saveLossCarryForward,
    submitManualEvent,
    type LossCarryForwardEntry
  } from '../api';

  interface Props {
    open?: boolean;
    onclose?: () => void;
    onsaved?: () => Promise<void> | void;
  }

  let { open = false, onclose, onsaved }: Props = $props();

  type ModalTab = 'event' | 'fmv' | 'sec74';
  let activeTab = $state<ModalTab>('event');
  let saving = $state(false);
  let statusMsg = $state<{ tone: 'ok' | 'err'; text: string } | null>(null);

  // Manual Event fields
  let assetId = $state('');
  let assetName = $state('');
  let folioNo = $state('');
  let eventType = $state<'ACQUISITION' | 'DISPOSAL' | 'BONUS' | 'SPLIT'>('ACQUISITION');
  let eventDate = $state(new Date().toISOString().slice(0, 10));
  let units = $state('');
  let pricePerUnit = $state('');

  // 2018 FMV fields
  let fmvIsin = $state('');
  let fmvValue = $state('');

  // Sec 74 Carry-Forward fields
  let sec74Fy = $state('2026-27');
  let stclBf = $state('0');
  let ltclBf = $state('0');
  let carryForwardList = $state<LossCarryForwardEntry[]>([]);

  $effect(() => {
    if (open && activeTab === 'sec74') {
      fetchLossCarryForwards()
        .then((rows) => { carryForwardList = rows; })
        .catch(() => {});
    }
  });

  async function handleSaveEvent() {
    saving = true;
    statusMsg = null;
    try {
      const u = Number(units);
      const p = Number(pricePerUnit);
      const res = await submitManualEvent({
        assetId: assetId.trim(),
        assetName: assetName.trim() || undefined,
        isin: assetId.trim(),
        folioNo: folioNo.trim() || undefined,
        eventType,
        eventDate,
        units: u,
        pricePerUnit: p
      });
      statusMsg = { tone: 'ok', text: `Recorded manual event ${res.eventId}` };
      await onsaved?.();
    } catch (e: unknown) {
      statusMsg = { tone: 'err', text: e instanceof Error ? e.message : 'Failed to save event' };
    } finally {
      saving = false;
    }
  }

  async function handleSaveFmv() {
    saving = true;
    statusMsg = null;
    try {
      const res = await saveFmv2018(fmvIsin.trim(), Number(fmvValue));
      statusMsg = { tone: 'ok', text: `Saved 2018-01-31 FMV ₹${res.fmv} for ${res.isin}` };
      await onsaved?.();
    } catch (e: unknown) {
      statusMsg = { tone: 'err', text: e instanceof Error ? e.message : 'Failed to save FMV' };
    } finally {
      saving = false;
    }
  }

  async function handleSaveSec74() {
    saving = true;
    statusMsg = null;
    try {
      await saveLossCarryForward(sec74Fy.trim(), Number(stclBf) || 0, Number(ltclBf) || 0);
      carryForwardList = await fetchLossCarryForwards();
      statusMsg = { tone: 'ok', text: `Saved Sec 74 carry-forward for FY ${sec74Fy}` };
      await onsaved?.();
    } catch (e: unknown) {
      statusMsg = { tone: 'err', text: e instanceof Error ? e.message : 'Failed to save Sec 74 entry' };
    } finally {
      saving = false;
    }
  }
</script>

{#if open}
  <div
    id="manualLedgerModal"
    class="modal-backdrop"
    role="presentation"
    onclick={onclose}
    onkeydown={(e) => { if (e.key === 'Escape') onclose?.(); }}
  >
    <div
      class="ledger-modal-card"
      role="dialog"
      aria-modal="true"
      aria-labelledby="manual-ledger-title"
      tabindex="-1"
      onclick={(e) => e.stopPropagation()}
    >
      <div class="modal-header">
        <h3 id="manual-ledger-title" class="modal-title">Ledger Adjustments & Tax Overrides</h3>
        <button type="button" class="close-btn" onclick={onclose} aria-label="Close dialog">
          <X size={16} />
        </button>
      </div>

      <div class="tab-strip">
        <button type="button" class:active={activeTab === 'event'} onclick={() => { activeTab = 'event'; statusMsg = null; }}>
          Manual Transaction
        </button>
        <button type="button" class:active={activeTab === 'fmv'} onclick={() => { activeTab = 'fmv'; statusMsg = null; }}>
          2018-01-31 FMV
        </button>
        <button type="button" class:active={activeTab === 'sec74'} onclick={() => { activeTab = 'sec74'; statusMsg = null; }}>
          Sec 74 Carry-Forward
        </button>
      </div>

      <div class="modal-body">
        {#if activeTab === 'event'}
          <div class="form-grid">
            <label>
              <span>ISIN / Asset ID *</span>
              <input type="text" placeholder="INF109KC12U0" bind:value={assetId} class="mono" />
            </label>
            <label>
              <span>Scheme Name</span>
              <input type="text" placeholder="Optional scheme name" bind:value={assetName} />
            </label>
            <label>
              <span>Folio No</span>
              <input type="text" placeholder="Optional folio" bind:value={folioNo} class="mono" />
            </label>
            <label>
              <span>Event Type *</span>
              <select bind:value={eventType}>
                <option value="ACQUISITION">ACQUISITION (Buy)</option>
                <option value="DISPOSAL">DISPOSAL (Sell)</option>
                <option value="BONUS">BONUS</option>
                <option value="SPLIT">SPLIT</option>
              </select>
            </label>
            <label>
              <span>Date *</span>
              <input type="date" bind:value={eventDate} class="mono" />
            </label>
            <label>
              <span>Units *</span>
              <input type="number" step="0.0001" placeholder="100.000" bind:value={units} class="mono" />
            </label>
            <label>
              <span>NAV / Price per Unit (₹) *</span>
              <input type="number" step="0.01" placeholder="150.00" bind:value={pricePerUnit} class="mono" />
            </label>
          </div>
          <div class="actions">
            <button type="button" class="btn-primary" disabled={saving || !assetId.trim() || !units || !pricePerUnit} onclick={handleSaveEvent}>
              {saving ? 'Saving...' : 'Append to Ledger'}
            </button>
          </div>
        {:else if activeTab === 'fmv'}
          <p class="hint">Set Section 55(2)(ac) grandfathered Fair Market Value as of 31-Jan-2018 for legacy equity lots.</p>
          <div class="form-grid">
            <label>
              <span>ISIN *</span>
              <input type="text" placeholder="INF109KC12U0" bind:value={fmvIsin} class="mono" />
            </label>
            <label>
              <span>2018-01-31 NAV / FMV (₹) *</span>
              <input type="number" step="0.01" placeholder="85.40" bind:value={fmvValue} class="mono" />
            </label>
          </div>
          <div class="actions">
            <button type="button" class="btn-primary" disabled={saving || !fmvIsin.trim() || !fmvValue} onclick={handleSaveFmv}>
              {saving ? 'Saving...' : 'Save 2018 FMV'}
            </button>
          </div>
        {:else}
          <p class="hint">Record brought-forward STCL and LTCL (Section 74) available to offset gains in the selected FY.</p>
          <div class="form-grid">
            <label>
              <span>Fiscal Year (FY)</span>
              <input type="text" placeholder="2026-27" bind:value={sec74Fy} class="mono" />
            </label>
            <label>
              <span>Brought-Forward STCL (₹)</span>
              <input type="number" step="0.01" bind:value={stclBf} class="mono" />
            </label>
            <label>
              <span>Brought-Forward LTCL (₹)</span>
              <input type="number" step="0.01" bind:value={ltclBf} class="mono" />
            </label>
          </div>
          <div class="actions">
            <button type="button" class="btn-primary" disabled={saving || !sec74Fy.trim()} onclick={handleSaveSec74}>
              {saving ? 'Saving...' : 'Save Sec 74 Balances'}
            </button>
          </div>
          {#if carryForwardList.length > 0}
            <div class="cf-list">
              {#each carryForwardList as item (item.fy)}
                <div class="cf-row mono">
                  <span>FY {item.fy}</span>
                  <span>STCL: ₹{item.stclBroughtForward.toLocaleString('en-IN')}</span>
                  <span>LTCL: ₹{item.ltclBroughtForward.toLocaleString('en-IN')}</span>
                </div>
              {/each}
            </div>
          {/if}
        {/if}

        {#if statusMsg}
          <div class="status-banner" class:is-err={statusMsg.tone === 'err'} role="status">
            {statusMsg.text}
          </div>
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

  .ledger-modal-card {
    width: min(640px, 100%);
    background: var(--bg-surface);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-md);
    overflow: hidden;
  }

  .modal-header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 1rem 1.25rem;
    border-bottom: 1px solid var(--border-hair);
  }

  .modal-title {
    margin: 0;
    font-size: 1rem;
    font-weight: 600;
    color: var(--ink-primary);
  }

  .close-btn {
    background: transparent;
    border: 1px solid var(--border-hair);
    color: var(--ink-muted);
    border-radius: var(--radius-sm);
    padding: 0.25rem;
    cursor: pointer;
  }

  .tab-strip {
    display: flex;
    gap: 0.25rem;
    padding: 0.6rem 1.25rem 0;
    border-bottom: 1px solid var(--border-hair);
  }

  .tab-strip button {
    background: transparent;
    border: none;
    border-bottom: 2px solid transparent;
    color: var(--ink-muted);
    padding: 0.5rem 0.75rem;
    font-size: 0.82rem;
    cursor: pointer;
  }

  .tab-strip button.active {
    color: var(--state-action);
    border-bottom-color: var(--state-action);
    font-weight: 600;
  }

  .modal-body {
    padding: 1.1rem 1.25rem;
  }

  .hint {
    margin: 0 0 0.9rem;
    font-size: 0.82rem;
    color: var(--ink-muted);
  }

  .form-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
    gap: 0.75rem;
  }

  .form-grid label {
    display: flex;
    flex-direction: column;
    gap: 0.3rem;
    font-size: 0.78rem;
    color: var(--ink-secondary);
  }

  .form-grid input,
  .form-grid select {
    padding: 0.5rem 0.65rem;
    border-radius: var(--radius-sm);
    border: 1px solid var(--border-strong);
    background: var(--bg-canvas);
    color: var(--ink-primary);
    font-size: 0.85rem;
  }

  .actions {
    margin-top: 1rem;
    display: flex;
    justify-content: flex-end;
  }

  .btn-primary {
    background: var(--state-action);
    color: #0b0e14;
    border: none;
    border-radius: var(--radius-sm);
    padding: 0.5rem 1rem;
    font-weight: 600;
    cursor: pointer;
  }

  .btn-primary:disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }

  .cf-list {
    margin-top: 1rem;
    border-top: 1px solid var(--border-hair);
    padding-top: 0.75rem;
    display: grid;
    gap: 0.4rem;
  }

  .cf-row {
    display: flex;
    justify-content: space-between;
    font-size: 0.8rem;
    color: var(--ink-secondary);
    padding: 0.35rem 0.5rem;
    background: var(--bg-canvas);
    border-radius: var(--radius-sm);
  }

  .status-banner {
    margin-top: 0.9rem;
    padding: 0.6rem 0.8rem;
    border-radius: var(--radius-sm);
    font-size: 0.82rem;
    background: var(--state-ok-soft);
    border: 1px solid var(--state-ok);
    color: var(--state-ok);
  }

  .status-banner.is-err {
    background: var(--state-danger-soft);
    border-color: var(--state-danger);
    color: var(--state-danger);
  }
</style>
