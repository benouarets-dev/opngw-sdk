package opngw_test

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

func Example() {
	ctx := context.Background()
	env, err := opngw.FromEnv()
	if err != nil {
		log.Fatal(err)
	}

	cache, err := env.SQLite("cache")
	if err != nil {
		log.Fatal(err)
	}
	row, err := cache.Prepare("select id, name from carts where id = ?").Bind(42).First(ctx)
	switch {
	case errors.Is(err, opngw.ErrNoRows):
		log.Print("no cart 42")
	case err != nil:
		log.Fatal(err)
	default:
		var id int64
		var name string
		if err := row.Scan(&id, &name); err != nil {
			log.Fatal(err)
		}
	}

	files, err := env.Bucket("files")
	if err != nil {
		log.Fatal(err)
	}
	if _, err := files.Put(ctx, "receipts/42.txt", strings.NewReader("paid"), &opngw.PutOptions{
		HTTPMetadata: opngw.HTTPMetadata{ContentType: "text/plain"},
	}); err != nil {
		log.Fatal(err)
	}

	db, err := env.Postgres("db")
	if err != nil {
		log.Fatal(err)
	}
	dsn, err := db.ConnectionString(ctx) // for pgx, lib/pq, …
	if err != nil {
		log.Fatal(err)
	}
	_ = dsn
}

func ExampleSQLite_Batch() {
	ctx := context.Background()
	env, _ := opngw.FromEnv()
	cache, err := env.SQLite("cache")
	if err != nil {
		log.Fatal(err)
	}
	// All statements or none.
	results, err := cache.Batch(ctx,
		cache.Prepare("insert into carts (id, name) values (?, ?)").Bind(1, "Ada"),
		cache.Prepare("update stock set count = count - 1 where item = ?").Bind("book"),
		cache.Prepare("select count(*) from carts"),
	)
	var e *opngw.Error
	if errors.As(err, &e) && errors.Is(err, opngw.ErrSQLite) {
		log.Fatalf("SQL error %s: %s", e.Code, e.Message)
	}
	if err != nil {
		log.Fatal(err)
	}
	log.Print(results[0].Meta.LastRowID, results[2].Rows[0].Values[0])
}

func ExampleBucket_Get() {
	ctx := context.Background()
	env, _ := opngw.FromEnv()
	files, err := env.Bucket("files")
	if err != nil {
		log.Fatal(err)
	}
	obj, err := files.Get(ctx, "videos/intro.mp4", &opngw.GetOptions{Range: &opngw.Range{Offset: 0, Length: 1 << 20}})
	switch {
	case errors.Is(err, opngw.ErrObjectNotFound):
		log.Print("no such video")
		return
	case errors.Is(err, opngw.ErrRangeNotSatisfiable):
		var e *opngw.Error
		errors.As(err, &e)
		log.Printf("the video has only %d bytes", e.Size)
		return
	case err != nil:
		log.Fatal(err)
	}
	defer obj.Body.Close()
	if _, err := io.Copy(os.Stdout, obj.Body); err != nil {
		log.Fatal(err)
	}
}

func ExampleBucket_All() {
	ctx := context.Background()
	env, _ := opngw.FromEnv()
	files, err := env.Bucket("files")
	if err != nil {
		log.Fatal(err)
	}
	for obj, err := range files.All(ctx, &opngw.ListOptions{Prefix: "receipts/"}) {
		if err != nil {
			log.Fatal(err)
		}
		log.Print(obj.Key, obj.Size)
	}
}

func ExamplePostgres_Open() {
	ctx := context.Background()
	env, _ := opngw.FromEnv()
	pg, err := env.Postgres("db")
	if err != nil {
		log.Fatal(err)
	}
	// Any database/sql driver registered under that name, e.g. with
	// import _ "github.com/jackc/pgx/v5/stdlib".
	db, err := pg.Open(ctx, "pgx", opngw.RoleApp)
	if err != nil {
		log.Fatal(err)
	}
	defer db.Close()
}

func ExampleInvocations() {
	type order struct {
		Order int `json:"order"`
	}
	checkout := opngw.WorkflowFunc(func(ctx context.Context, event opngw.WorkflowEvent, step *opngw.Step) (any, error) {
		var params order
		if err := event.Decode(&params); err != nil {
			return nil, opngw.NonRetryable(err)
		}
		id, err := opngw.Do(step, "reserve", func(ctx context.Context) (int, error) {
			return params.Order * 10, nil // a call to the stock service
		})
		if err != nil {
			return nil, err
		}
		if err := step.Sleep("cool-off", 10*time.Minute); err != nil {
			return nil, err
		}
		approval, err := opngw.WaitForEvent[struct{ By string }](step, "approval", "approved", 24*time.Hour)
		if err != nil {
			return nil, err // errors.Is(err, opngw.ErrWaitTimeout) after a day
		}
		return opngw.Do(step, "pay", func(ctx context.Context) (string, error) {
			return fmt.Sprintf("order %d paid, approved by %s", id, approval.By), nil
		}, opngw.WithRetries(5, 30*time.Second, opngw.BackoffExponential))
	})
	app := http.NewServeMux()
	server := &opngw.Invocations{
		Scheduled: func(ctx context.Context, c opngw.ScheduledController) error {
			log.Printf("cron %s due at %s", c.Cron, c.ScheduledTime)
			return nil
		},
		Workflow: checkout,
		Next:     app, // every other request
	}
	_ = http.ListenAndServe(":8080", server)
}
