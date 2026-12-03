import { sql } from "../src/index.js"
import {
  boolean,
  index,
  integer,
  json,
  real,
  relations,
  table,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "../src/index.js"

export const customers = table(
  "customers",
  {
    id: integer().primaryKey().identity(),
    name: text().notNull(),
    email: text().notNull(),
    vip: boolean().notNull().default(false),
    createdAt: timestamp().notNull().defaultNow(),
  },
  (t) => [uniqueIndex("customers_email_key").on(t.email)],
)

export const orders = table(
  "orders",
  {
    id: integer().primaryKey().identity(),
    ref: uuid().notNull().defaultRandom(),
    customerId: integer()
      .notNull()
      .references(() => customers.id, { onDelete: "cascade" }),
    status: text(undefined, { enum: ["open", "paid", "cancelled"] })
      .notNull()
      .default("open"),
    meta: json<{ source: string }>(),
  },
  (t) => [index("orders_customer_idx").on(t.customerId)],
)

export const orderLines = table("order_lines", {
  id: integer().primaryKey().identity(),
  orderId: integer()
    .notNull()
    .references(() => orders.id, { onDelete: "cascade" }),
  sku: text().notNull(),
  quantity: integer().notNull().default(1),
  price: real().notNull(),
})

export const customersRelations = relations(customers, ({ many }) => ({
  orders: many(orders),
}))

export const ordersRelations = relations(orders, ({ one, many }) => ({
  customer: one(customers, { fields: [orders.customerId], references: [customers.id] }),
  lines: many(orderLines),
}))

export const orderLinesRelations = relations(orderLines, ({ one }) => ({
  order: one(orders),
}))

/** Hand-written SQLite DDL until migrations exist. */
export const SQLITE_DDL = `
CREATE TABLE customers (id integer PRIMARY KEY, name text NOT NULL, email text NOT NULL, vip integer NOT NULL DEFAULT 0,
  created_at text NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))) ;
CREATE UNIQUE INDEX customers_email_key ON customers (email);
CREATE TABLE orders (id integer PRIMARY KEY, ref text NOT NULL, customer_id integer NOT NULL REFERENCES customers (id) ON DELETE CASCADE,
  status text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'paid', 'cancelled')), meta text);
CREATE TABLE order_lines (id integer PRIMARY KEY, order_id integer NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
  sku text NOT NULL, quantity integer NOT NULL DEFAULT 1, price real NOT NULL);
`

export const totalExpr = sql<number>`sum(${orderLines.quantity} * ${orderLines.price})`
