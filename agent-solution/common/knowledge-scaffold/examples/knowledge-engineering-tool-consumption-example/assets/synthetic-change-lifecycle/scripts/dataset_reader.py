#!/usr/bin/env python3
"""Query offline synthetic fixtures with a field-level knowledge cutoff.

The standard data contract lives in mappings/object-data-mappings.json. This
script is an offline compatibility path for the self-contained example only.
"""
import argparse
import csv
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import json
import logging
from pathlib import Path
import re
import sqlite3
import sys

PACKAGE = Path(__file__).resolve().parents[1]
MAPPING_PATH = Path('mappings/object-data-mappings.json')
FIXTURE_PATH = Path('scripts/offline-fixtures')
CUTOFF_PATTERN = (
    r'\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}'
    r'(?::\d{2})?(?:Z|[+-]\d{2}:\d{2})?'
)
SUBFACTS = {
    'change_order': [
        (
            'execution_approved_at',
            'execution_recorded_at',
            (
                'execution_approved_at',
                'execution_recorded_at',
                'execution_valid_from',
                'execution_valid_to',
            ),
        ),
    ],
    'product': [
        (
            'delivered_at',
            'delivery_recorded_at',
            (
                'delivered_at',
                'delivery_recorded_at',
                'delivery_quality_id',
                'delivery_note',
            ),
        ),
    ],
    'product_material': [
        (
            'approved_at',
            'approval_recorded_at',
            ('approved_at', 'approval_recorded_at'),
        ),
        (
            'cancelled_at',
            'cancellation_recorded_at',
            (
                'cancelled_at',
                'cancellation_recorded_at',
            ),
        ),
    ],
    'task': [
        (
            'actual_start',
            'start_recorded_at',
            ('actual_start', 'start_recorded_at'),
        ),
        (
            'actual_end',
            'end_recorded_at',
            (
                'actual_end',
                'end_recorded_at',
                'execution_note',
            ),
        ),
    ],
}


def whole_number(value):
    """Accept integer-valued JSON numbers serialized as either 200 or 200.0."""
    try:
        number = Decimal(value)
    except InvalidOperation as exc:
        raise argparse.ArgumentTypeError('requires a whole number') from exc
    if not number.is_finite() or number != number.to_integral_value():
        raise argparse.ArgumentTypeError('requires a whole number')
    return int(number)


def normalize(value):
    if not re.fullmatch(CUTOFF_PATTERN, value):
        raise ValueError(
            'cutoff requires date and time; timezone-free means UTC'
        )
    dt = datetime.fromisoformat(value.replace('Z', '+00:00'))
    return (dt.replace(tzinfo=dt.tzinfo or timezone.utc)
            .astimezone(timezone.utc)
            .isoformat(timespec='seconds')
            .replace('+00:00', 'Z'))


def load_schemas(package):
    mapping = json.loads((package / MAPPING_PATH).read_text(encoding='utf-8'))
    if mapping.get('schema_version') != '0.1':
        raise ValueError('Unsupported object data mapping version')
    schemas = {}
    for object_key, object_mapping in mapping.get('objects', {}).items():
        resource = object_mapping.get('resource')
        fields = object_mapping.get('fields')
        if not resource or not isinstance(fields, dict) or resource in schemas:
            raise ValueError(
                'Invalid or duplicate object data mapping resource'
            )
        schemas[resource] = {
            'object_key': object_key,
            'primary_key': object_mapping.get('primary_key', []),
            'fields': [
                {
                    'key': key,
                    'type': value.get('type', 'string'),
                    'required': value.get('required', False),
                }
                for key, value in fields.items()
            ],
        }
    if not schemas:
        raise ValueError('Object data mapping contains no queryable objects')
    return mapping, schemas


def resolve_resources(requested, schemas):
    aliases = {resource: resource for resource in schemas}
    for resource, schema in schemas.items():
        object_key = schema['object_key']
        if object_key in aliases and aliases[object_key] != resource:
            raise ValueError('Ambiguous object data mapping key')
        aliases[object_key] = resource
    try:
        return [aliases[name] for name in requested]
    except KeyError as exc:
        raise ValueError(
            'Requested table unavailable under the object data mapping'
        ) from exc


def parse_csv_value(value, field_type):
    if value == '':
        return None
    if field_type != 'number':
        return value
    if re.fullmatch(r'[+-]?\d+', value):
        return int(value)
    try:
        return float(value)
    except ValueError as exc:
        raise ValueError('Invalid number in offline CSV fixture') from exc


def load_fixture(package, name, schema):
    source = package / FIXTURE_PATH / (name + '.csv')
    keys = [field['key'] for field in schema['fields']]
    field_types = {
        field['key']: field['type'] for field in schema['fields']
    }
    required = {
        field['key'] for field in schema['fields'] if field['required']
    }
    primary_key = schema['primary_key']
    if not primary_key or not set(primary_key) <= set(keys):
        raise ValueError('Invalid primary key in object data mapping')
    with source.open(encoding='utf-8', newline='') as stream:
        reader = csv.DictReader(stream)
        if (
            reader.fieldnames != keys
            or len(set(reader.fieldnames or [])) != len(keys)
        ):
            raise ValueError('Offline CSV header differs from data mapping')
        payload = []
        identities = set()
        for source_row in reader:
            if None in source_row or set(source_row) != set(keys):
                raise ValueError('Offline CSV row differs from data mapping')
            row = {
                key: parse_csv_value(source_row[key], field_types[key])
                for key in keys
            }
            if any(row[key] is None for key in required):
                raise ValueError('Required field is empty in offline CSV')
            identity = tuple(row[key] for key in primary_key)
            if identity in identities:
                raise ValueError('Duplicate primary key in offline CSV')
            identities.add(identity)
            payload.append(row)
    return payload


def visible_rows(package, name, schema, schemas, cutoff):
    payload = load_fixture(package, name, schema)
    # Design lines are published atomically with their owning change; they do
    # not carry a separate timestamp in this intentionally small schema.
    visible_changes = None
    if name == 'design_line':
        change_rows = visible_rows(
            package, 'change_order', schemas['change_order'], schemas, cutoff
        )
        visible_changes = {row['change_id'] for row in change_rows}
    keys = [field['key'] for field in schema['fields']]
    expected = set(keys)
    result = []
    for original in payload:
        if set(original) != expected:
            raise ValueError('Offline CSV fields differ from data mapping')
        if visible_changes is not None and original['change_id'] not in visible_changes:
            continue
        boundary = original.get('recorded_at') or original.get('published_at')
        if boundary and boundary > cutoff:
            continue
        if name == 'task' and original['plan_published_at'] > cutoff:
            continue
        if original.get('event_at') and original['event_at'] > cutoff:
            continue
        row = {key: original[key] for key in keys}
        for happened, recorded, fields in SUBFACTS.get(name, []):
            unavailable = (
                not row.get(happened)
                or not row.get(recorded)
                or max(row[happened], row[recorded]) > cutoff
            )
            if unavailable:
                for field in fields:
                    row[field] = None
        result.append(row)
    return result


def query(
    *,
    package=PACKAGE,
    cutoff,
    table=None,
    filters=(),
    sql=None,
    tables=None,
    limit=100,
    offset=0,
):
    cutoff = normalize(cutoff)
    mapping, schema = load_schemas(package)
    allowed = set(schema)
    requested = (
        [table]
        if table
        else [
            item.strip()
            for item in (tables or '').split(',')
            if item.strip()
        ]
    )
    if not requested:
        raise ValueError(
            'Requested table unavailable under the object data mapping'
        )
    requested = resolve_resources(requested, schema)
    if table:
        table = requested[0]
    if any(name not in allowed for name in requested):
        raise ValueError(
            'Requested table unavailable under the object data mapping'
        )
    if not 1 <= limit <= 200 or offset < 0:
        raise ValueError('limit must be 1..200 and offset nonnegative')
    if table and (sql or tables):
        raise ValueError('Use table/filter OR sql/tables, not both')
    if not table and (not sql or filters):
        raise ValueError('SQL requires tables, without filter')
    db = sqlite3.connect(':memory:')
    db.row_factory = sqlite3.Row
    try:
        counts = {}
        for name in dict.fromkeys(requested):
            fields = schema[name]['fields']
            db.execute(
                'CREATE TABLE "' + name + '" ('
                + ','.join(
                    '"' + f['key'] + '" '
                    + ('NUMERIC' if f['type'] == 'number' else 'TEXT')
                    for f in fields)
                + ')')
            rows = visible_rows(package, name, schema[name], schema, cutoff)
            counts[name] = len(rows)
            placeholders = ','.join('?' for _ in fields)
            db.executemany(
                'INSERT INTO "' + name + '" VALUES (' + placeholders + ')',
                [tuple(row[field['key']] for field in fields) for row in rows],
            )
        params = []
        if table:
            clauses = []
            keys = {f['key'] for f in schema[table]['fields']}
            for value in filters:
                key, sep, val = value.partition('=')
                if not sep or key not in keys:
                    raise ValueError(
                        'Unknown filter field on '
                        + table
                        + '. Available fields: '
                        + ','.join(sorted(keys))
                        + '. Check object relations before joining '
                        + 'other tables'
                    )
                clauses.append('CAST("' + key + '" AS TEXT)=?')
                params.append(val)
            where = ' WHERE ' + ' AND '.join(clauses) if clauses else ''
            sql = 'SELECT * FROM "' + table + '"' + where
        if not re.match(r'^\s*(SELECT|WITH)\b', sql, re.I):
            raise ValueError('Only a single read-only SELECT is supported')
        sql = sql.strip().rstrip(';')
        db.commit()
        db.execute('PRAGMA query_only=ON')

        def authorize(action, arg1, arg2, *_):
            if action == sqlite3.SQLITE_READ:
                return (
                    sqlite3.SQLITE_OK
                    if arg1 in requested
                    else sqlite3.SQLITE_DENY
                )
            if action == sqlite3.SQLITE_FUNCTION:
                return (
                    sqlite3.SQLITE_DENY
                    if arg2 in ('load_extension', 'readfile', 'writefile')
                    else sqlite3.SQLITE_OK
                )
            return (
                sqlite3.SQLITE_OK
                if action in (sqlite3.SQLITE_SELECT, sqlite3.SQLITE_RECURSIVE)
                else sqlite3.SQLITE_DENY
            )

        db.set_authorizer(authorize)
        steps = [0]

        def bounded():
            steps[0] += 1
            return int(steps[0] > 1000)

        db.set_progress_handler(bounded, 1000)
        # Bound memory and return an explicit continuation offset.
        cursor = db.execute(
            'SELECT * FROM (' + sql + ') LIMIT ? OFFSET ?',
            params + [limit + 1, offset],
        )
        selected = [dict(r) for r in cursor.fetchall()]
        more = len(selected) > limit
        return {
            'success': True,
            'source_tables': requested,
            'cutoff': cutoff,
            'temporal_filter_applied': True,
            'unavailable_subfacts': (
                'null is not evidence of nonoccurrence, zero or future denial'
            ),
            'null_semantics': {
                'temporal_fields': {
                    name: [
                        field
                        for _, _, fields in SUBFACTS.get(name, [])
                        for field in fields
                    ]
                    for name in requested
                },
                'meaning': (
                    '这些时点字段的null仅表示截至本次查询没有可确认的该项事实'
                    '或不适用。不能据此断言实际未发生、未来不会发生或未来没有'
                    '授权；不返回被遮蔽值及其未来日期。'
                ),
                'other_fields': (
                    '其他null表示字段没有值；聚合null可能是无匹配记录，须核验范围。'
                ),
            },
            'visible_source_row_counts': counts,
            'visibility_dependencies': (
                {'design_line': ['change_order']} if 'design_line' in requested else {}
            ),
            'query': sql,
            'rows': selected[:limit],
            'row_count': min(len(selected), limit),
            'offset': offset,
            'limit': limit,
            'has_more': more,
            'next_offset': offset + limit if more else None,
            'mapping_schema_version': mapping['schema_version'],
            'data_mode': 'offline_synthetic_fixture',
            'synthetic': True,
            'business_conclusions_computed': False,
        }
    finally:
        db.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--cutoff', required=True)
    parser.add_argument('--table')
    parser.add_argument('--filter', action='append', default=[])
    parser.add_argument('--sql')
    parser.add_argument('--tables')
    parser.add_argument('--limit', type=whole_number, default=100)
    parser.add_argument('--offset', type=whole_number, default=0)
    args = parser.parse_args()
    logger = logging.Logger(__name__, level=logging.INFO)
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter('%(message)s'))
    logger.addHandler(handler)
    try:
        result = query(
            cutoff=args.cutoff,
            table=args.table,
            filters=args.filter,
            sql=args.sql,
            tables=args.tables,
            limit=args.limit,
            offset=args.offset,
        )
        logger.info(
            json.dumps(result, ensure_ascii=False, separators=(',', ':'))
        )
        return 0
    except (ValueError, OSError, KeyError, sqlite3.Error) as exc:
        message = (
            str(exc)
            if isinstance(exc, (ValueError, sqlite3.Error))
            else 'Package data unavailable'
        )
        logger.info(
            json.dumps(
                {
                    'success': False,
                    'query_error': 'QUERY_INPUT_OR_EVIDENCE_ERROR',
                    'message': message,
                    'rows': None,
                    'retryable_after_correction': True,
                },
                ensure_ascii=False,
            )
        )
        # Let the caller correct a rejected read.
        # Never return a false empty set.
        return 0


if __name__ == '__main__':
    raise SystemExit(main())
