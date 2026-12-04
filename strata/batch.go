package strata

import (
	"context"
	"errors"
)

// Batch collects statements and runs them atomically: on the SQLite binding as one request,
// which the database runs as one transaction (D1's batch, ADR-0083); on database/sql in a
// transaction (a savepoint inside one). Queue statements with [Table.In] (generated code:
// q.Batch().<Table>.Insert(…)), run them with Run, then read every result with Pending.Get.
//
// The batch is all or nothing for database errors: a failing statement rolls back every
// statement and Run returns its error. A statement whose result is "no row" (ErrNotFound,
// ErrConflict) is not a failure; its Pending reports it.
type Batch struct {
	db      *DB
	stmts   []*stmt
	err     error
	ran     bool
	pending []interface{ fail(error) }
}

// Batch returns an empty batch on the database.
func (db *DB) Batch() *Batch { return &Batch{db: db} }

// Len returns the number of queued statements.
func (b *Batch) Len() int { return len(b.stmts) }

// Pending is the result of a statement in a batch, there after Run.
type Pending[T any] struct {
	value T
	err   error
	done  bool
}

// Get returns the statement's result once the batch ran.
func (p *Pending[T]) Get() (T, error) {
	if !p.done {
		var zero T
		return zero, errors.New("strata: the batch has not run")
	}
	return p.value, p.err
}

func (p *Pending[T]) fail(err error) {
	p.done = true
	p.err = err
}

// add queues a prepared statement: add[T](b)(t.prepX(…)). Errors of preparing it fail the
// batch's Run.
func add[T any](b *Batch) func(s *stmt, result func() (T, error), err error) *Pending[T] {
	return func(s *stmt, result func() (T, error), err error) *Pending[T] {
		p := &Pending[T]{}
		b.pending = append(b.pending, p)
		if b.ran {
			err = errors.Join(err, errors.New("strata: the batch already ran"))
		}
		if err != nil {
			if b.err == nil {
				b.err = err
			}
			return p
		}
		// Errors of reading the rows belong to the statement, not to the batch.
		if row := s.row; row != nil {
			s.row = func(scan func(dest ...any) error) error {
				if p.err == nil {
					p.err = row(scan)
				}
				return nil
			}
		}
		done := s.done
		s.done = func(changes int64) error {
			if p.err == nil && done != nil {
				p.err = done(changes)
			}
			if p.err == nil {
				p.value, p.err = result()
			}
			p.done = true
			return nil
		}
		b.stmts = append(b.stmts, s)
		return p
	}
}

// Run runs the queued statements atomically. Without statements it does nothing.
func (b *Batch) Run(ctx context.Context) error {
	if b.ran {
		return errors.New("strata: the batch already ran")
	}
	b.ran = true
	err := b.err
	if err == nil && len(b.stmts) > 0 {
		err = b.db.runBatch(ctx, b.stmts)
	}
	if err != nil {
		for _, p := range b.pending {
			p.fail(err)
		}
	}
	return err
}

func (db *DB) runBatch(ctx context.Context, stmts []*stmt) error {
	if br, ok := db.conn.(bindingRunner); ok {
		return br.batch(ctx, stmts)
	}
	return db.Transaction(ctx, func(tx *DB) error {
		for _, s := range stmts {
			if err := tx.run(ctx, s); err != nil {
				return err
			}
		}
		return nil
	})
}

// BatchTable queues the statements of one table in a batch (Table.In).
type BatchTable[R, I, U, K any] struct {
	t Table[R, I, U, K]
	b *Batch
}

// In returns the table's statements for the batch. The batch must be one of the same
// database (q.Batch() in generated code).
func (t Table[R, I, U, K]) In(b *Batch) BatchTable[R, I, U, K] {
	if b.db != t.db && b.err == nil {
		b.err = invalidf("table %s of another database (or tenant scope) in a batch", t.spec.def.Name)
	}
	return BatchTable[R, I, U, K]{t: t, b: b}
}

// Get queues Table.Get (no With in a batch).
func (bt BatchTable[R, I, U, K]) Get(key K, opts ...Option) *Pending[*R] {
	o := collect(opts)
	if err := noWith(o, "a batch"); err != nil {
		return add[*R](bt.b)(nil, nil, err)
	}
	return add[*R](bt.b)(bt.t.prepGet(key, o))
}

// First queues Table.First (no With in a batch).
func (bt BatchTable[R, I, U, K]) First(opts ...Option) *Pending[*R] {
	o := collect(opts)
	if err := noWith(o, "a batch"); err != nil {
		return add[*R](bt.b)(nil, nil, err)
	}
	return add[*R](bt.b)(bt.t.prepFirst(o))
}

// List queues Table.List (no With in a batch).
func (bt BatchTable[R, I, U, K]) List(opts ...Option) *Pending[[]R] {
	o := collect(opts)
	if err := noWith(o, "a batch"); err != nil {
		return add[[]R](bt.b)(nil, nil, err)
	}
	return add[[]R](bt.b)(bt.t.prepList(o))
}

// Count queues Table.Count.
func (bt BatchTable[R, I, U, K]) Count(opts ...Option) *Pending[int64] {
	return add[int64](bt.b)(bt.t.prepCount(collect(opts)))
}

// Insert queues Table.Insert.
func (bt BatchTable[R, I, U, K]) Insert(v I) *Pending[*R] {
	return add[*R](bt.b)(bt.t.prepInsert(v))
}

// Upsert queues Table.Upsert.
func (bt BatchTable[R, I, U, K]) Upsert(v I, c Conflict[R, U]) *Pending[*R] {
	return add[*R](bt.b)(bt.t.prepUpsert(v, c))
}

// Update queues Table.Update.
func (bt BatchTable[R, I, U, K]) Update(key K, v U) *Pending[*R] {
	return add[*R](bt.b)(bt.t.prepUpdate(key, v))
}

// UpdateWhere queues Table.UpdateWhere.
func (bt BatchTable[R, I, U, K]) UpdateWhere(v U, conds ...Cond) *Pending[int64] {
	return add[int64](bt.b)(bt.t.prepUpdateWhere(v, conds))
}

// Delete queues Table.Delete.
func (bt BatchTable[R, I, U, K]) Delete(key K) *Pending[struct{}] {
	return add[struct{}](bt.b)(bt.t.prepDelete(key))
}

// DeleteWhere queues Table.DeleteWhere.
func (bt BatchTable[R, I, U, K]) DeleteWhere(conds ...Cond) *Pending[int64] {
	return add[int64](bt.b)(bt.t.prepDeleteWhere(conds, false))
}
