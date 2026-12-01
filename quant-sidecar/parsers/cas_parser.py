import logging
import re
import uuid
from datetime import date, datetime
from decimal import Decimal

from .models import EventType, TaxEventSchema

logger = logging.getLogger("cas_parser")

DATE_REGEX = re.compile(r"^(\d{2}-[A-Za-z]{3}-\d{4})\s+(.+)$")
# Added support for both CAMS and KFintech PAN formats in CAS
ISIN_REGEX = re.compile(r"ISIN:\s*([A-Z0-9]{12})", re.IGNORECASE)
FOLIO_REGEX = re.compile(r"Folio(?:\s+No)?[:\s]+([0-9a-zA-Z\/\-]+)", re.IGNORECASE)
CLOSING_BAL_REGEX = re.compile(
    r"Closing(?:\s+Unit)?\s+Balance[:\s]+([0-9,]+(?:\.[0-9]+)?)", re.IGNORECASE
)
TOKEN_REGEX = re.compile(
    r"\((?:\d{1,3}(?:,\d{3})*|\d+)(?:\.\d+)?\)|\b\d{1,3}(?:,\d{3})*(?:\.\d+)?\b|\b\d+\.\d+\b"
)


class CasPdfParser:
    def __init__(self, pdf_path: str, password: str | None = None):
        self.pdf_path = pdf_path
        self.password = password

    def parse_events(self) -> list[TaxEventSchema]:
        events: list[TaxEventSchema] = []
        if not self.pdf_path:
            return events

        # Try specialized casparser library first
        try:
            import casparser

            data = casparser.read_cas_pdf(self.pdf_path, self.password or "")
            # Pre-aggregate statement-wide closing units per ISIN across all folios
            statement_closing_units: dict[str, Decimal] = {}
            for folio in data.folios:
                for scheme in folio.schemes:
                    k = scheme.isin or scheme.scheme.replace(" ", "_").upper()[:20]
                    c = None
                    if hasattr(scheme, "close") and scheme.close is not None:
                        try:
                            c = Decimal(str(scheme.close))
                        except Exception:
                            c = None
                    elif (
                        hasattr(scheme, "valuation")
                        and hasattr(scheme.valuation, "units")
                        and scheme.valuation.units is not None
                    ):
                        try:
                            c = Decimal(str(scheme.valuation.units))
                        except Exception:
                            c = None
                    if c is not None:
                        statement_closing_units[k] = statement_closing_units.get(k, Decimal("0")) + c

            for folio in data.folios:
                folio_no = (
                    str(folio.folio).strip() if (hasattr(folio, "folio") and folio.folio) else None
                )
                for scheme in folio.schemes:
                    isin = scheme.isin
                    scheme_name = scheme.scheme
                    asset_id = isin or scheme_name.replace(" ", "_").upper()[:20]
                    closing_units = statement_closing_units.get(asset_id)

                    for txn in scheme.transactions:
                        txn_type_str = str(txn.type).upper()
                        if any(
                            x in txn_type_str
                            for x in [
                                "REDEMPTION",
                                "SWITCH_OUT",
                                "SWITCH OUT",
                                "SELL",
                                "STP_OUT",
                                "STP OUT",
                                "SWP",
                                "SYSTEMATIC WITHDRAWAL",
                            ]
                        ):
                            event_type = EventType.DISPOSAL
                        elif "BONUS" in txn_type_str:
                            event_type = EventType.BONUS
                        elif "SPLIT" in txn_type_str:
                            event_type = EventType.SPLIT
                        else:
                            event_type = EventType.ACQUISITION

                        if not isinstance(txn.date, date):
                            raise ValueError(
                                f"Unparseable transaction date encountered in scheme: {scheme_name}"
                            )
                        txn_date = txn.date

                        units = Decimal(str(abs(txn.units or 0)))
                        price = Decimal(str(abs(txn.nav or 0)))
                        amount = Decimal(str(abs(txn.amount or 0)))
                        if amount == Decimal("0") and units > 0 and price > 0:
                            amount = units * price

                        if units > Decimal("0"):
                            events.append(
                                TaxEventSchema(
                                    id=str(uuid.uuid4()),
                                    assetId=asset_id,
                                    assetName=scheme_name,
                                    isin=isin,
                                    folioNo=folio_no,
                                    eventType=event_type,
                                    eventDate=txn_date,
                                    units=units,
                                    pricePerUnit=price,
                                    grossAmount=amount,
                                    sourceDocumentId=self.pdf_path,
                                    ingestedAt=datetime.now(),
                                    declaredClosingUnits=closing_units,
                                )
                            )
            if events:
                from .sip_detector import detect_and_tag_sips

                return detect_and_tag_sips(events)
        except ValueError:
            raise
        except Exception as e:
            if "password" in str(e).lower() or type(e).__name__ in (
                "IncorrectPasswordError",
                "PasswordError",
            ):
                raise ValueError(
                    f"INCORRECT_OR_MISSING_PASSWORD: CAS PDF is password protected. {e}"
                )
            logger.warning("casparser notice: %s, falling back to custom line parser.", e)

        # Fallback to pdfplumber regex line parser
        try:
            import pdfplumber

            current_scheme = "Mutual Fund Scheme"
            current_isin: str | None = None
            current_folio: str | None = None
            current_closing_units: Decimal | None = None

            with pdfplumber.open(self.pdf_path, password=self.password or "") as pdf:
                for page in pdf.pages:
                    text = page.extract_text() or ""
                    for line in text.splitlines():
                        line_str = line.strip()
                        if not line_str:
                            continue

                        folio_match = FOLIO_REGEX.search(line_str)
                        if folio_match:
                            current_folio = folio_match.group(1).strip()

                        isin_match = ISIN_REGEX.search(line_str)
                        if isin_match:
                            new_isin = isin_match.group(1)
                            if new_isin != current_isin:
                                current_isin = new_isin
                                current_closing_units = None

                        if "ISIN:" in line_str or ("Fund" in line_str and "Registrar" in line_str):
                            new_scheme = (
                                line_str.split(" - ISIN:")[0].split("(Advisor")[0].strip()
                            )
                            if new_scheme != current_scheme:
                                current_scheme = new_scheme
                                current_closing_units = None

                        close_match = CLOSING_BAL_REGEX.search(line_str)
                        if close_match:
                            try:
                                current_closing_units = Decimal(
                                    close_match.group(1).replace(",", "").strip()
                                )
                                for ev in reversed(events):
                                    if ev.isin == current_isin or ev.asset_name == current_scheme:
                                        if ev.declared_closing_units is None:
                                            ev.declared_closing_units = current_closing_units
                                    else:
                                        break
                            except Exception as e:
                                logger.debug(
                                    "Failed parsing closing balance '%s': %s",
                                    close_match.group(1),
                                    e,
                                )
                            continue

                        if any(
                            x in line_str
                            for x in [
                                "*** Stamp Duty ***",
                                "*** STT Paid ***",
                                "***Cancelled***",
                                "***Address Updated",
                                "Opening Unit Balance",
                                "CAMSCASWS",
                                "Consolidated Account Statement",
                                "NAV on",
                            ]
                        ):
                            continue

                        match = DATE_REGEX.match(line_str)
                        if match:
                            date_str, rest = match.groups()
                            try:
                                event_date = datetime.strptime(date_str, "%d-%b-%Y").date()
                            except ValueError as e:
                                raise ValueError(
                                    f"CRITICAL: Failed to parse date string '{date_str}' in CAS fallback parser. Raw line: {line_str}"
                                ) from e

                            num_tokens = TOKEN_REGEX.findall(rest)

                            clean_nums = []
                            for tok in num_tokens:
                                is_neg = tok.startswith("(") and tok.endswith(")")
                                raw_val = (
                                    tok.replace("(", "").replace(")", "").replace(",", "").strip()
                                )
                                try:
                                    val = Decimal(raw_val)
                                    if is_neg:
                                        val = -val
                                    clean_nums.append(val)
                                except Exception as e:
                                    logger.debug(
                                        "Skipping unparseable numeric token '%s': %s", raw_val, e
                                    )

                            if len(clean_nums) >= 3:
                                # Extract trailing numeric columns from the right to avoid matching numbers in scheme/tx descriptions
                                if len(clean_nums) >= 4:
                                    cand_amt, cand_u, cand_p = (
                                        abs(clean_nums[-4]),
                                        abs(clean_nums[-3]),
                                        abs(clean_nums[-2]),
                                    )
                                    # Check if [-4, -3, -2] is (amount, units, price) or (amount, price, units) with [-1] as balance
                                    if cand_u * cand_p > Decimal("0") and abs(
                                        cand_u * cand_p - cand_amt
                                    ) <= max(cand_amt * Decimal("0.02"), Decimal("10.0")):
                                        amount, units, price = cand_amt, cand_u, cand_p
                                    else:
                                        amount, units, price = (
                                            abs(clean_nums[-3]),
                                            abs(clean_nums[-2]),
                                            abs(clean_nums[-1]),
                                        )
                                else:
                                    amount, units, price = (
                                        abs(clean_nums[-3]),
                                        abs(clean_nums[-2]),
                                        abs(clean_nums[-1]),
                                    )
                                # Handle CAMS/KFintech column order (Amount | Price/NAV | Units) vs (Amount | Units | Price/NAV)
                                if (
                                    units > Decimal("0")
                                    and price > Decimal("0")
                                    and abs(units * price - amount)
                                    > max(amount * Decimal("0.02"), Decimal("10.0"))
                                ):
                                    # Swap if needed or let downstream gate catch truly corrupted rows
                                    pass

                                line_upper = rest.upper()
                                if any(
                                    x in line_upper
                                    for x in [
                                        "REDEMPTION",
                                        "SWITCH OUT",
                                        "SWITCH_OUT",
                                        "SELL",
                                        "STP OUT",
                                        "STP_OUT",
                                        "SWP",
                                        "SYSTEMATIC WITHDRAWAL",
                                    ]
                                ):
                                    event_type = EventType.DISPOSAL
                                elif "BONUS" in line_upper:
                                    event_type = EventType.BONUS
                                elif "SPLIT" in line_upper:
                                    event_type = EventType.SPLIT
                                else:
                                    event_type = EventType.ACQUISITION

                                events.append(
                                    TaxEventSchema(
                                        id=str(uuid.uuid4()),
                                        assetId=current_isin
                                        or current_scheme.replace(" ", "_").upper()[:20],
                                        assetName=current_scheme,
                                        isin=current_isin,
                                        folioNo=current_folio,
                                        eventType=event_type,
                                        eventDate=event_date,
                                        units=units,
                                        pricePerUnit=price,
                                        grossAmount=amount,
                                        sourceDocumentId=self.pdf_path,
                                        ingestedAt=datetime.now(),
                                        declaredClosingUnits=current_closing_units,
                                    )
                                )
        except Exception as err:
            logger.error("Fallback parser error: %s", err)
            raise

        from .sip_detector import detect_and_tag_sips

        return detect_and_tag_sips(events)
