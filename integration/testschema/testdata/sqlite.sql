CREATE TABLE "customers" (
  "id" integer PRIMARY KEY,
  "name" text NOT NULL,
  "email" text,
  "tier" text NOT NULL DEFAULT 'free',
  "created_at" text NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  "deleted_at" text,
  "active" integer NOT NULL DEFAULT 1,
  "balance" integer NOT NULL DEFAULT 0,
  "score" real,
  "settings" text,
  "avatar" blob,
  "ref" text NOT NULL,
  "code" text NOT NULL,
  "prefs" text NOT NULL DEFAULT '{}',
  "home" text,
  CONSTRAINT "customers_email_key" UNIQUE ("email"),
  CONSTRAINT "customers_tier_check" CHECK ("tier" IN ('free', 'pro', 'enterprise-plus'))
);
-- strata:break
CREATE TABLE "projects" (
  "id" text PRIMARY KEY NOT NULL,
  "org_id" integer NOT NULL,
  "name" text NOT NULL,
  "api_url" text
);
-- strata:break
CREATE TABLE "order_items" (
  "order_id" integer NOT NULL,
  "line" integer NOT NULL,
  "qty" integer NOT NULL DEFAULT 1,
  "note" text,
  PRIMARY KEY ("order_id", "line"),
  CONSTRAINT "order_items_order_id_fkey" FOREIGN KEY ("order_id") REFERENCES "customers" ("id") ON DELETE CASCADE
);
-- strata:break
CREATE TABLE "tags" (
  "id" text PRIMARY KEY NOT NULL,
  "org_id" integer NOT NULL,
  "name" text NOT NULL,
  "uid" text NOT NULL,
  "seen_at" text NOT NULL,
  "uses" integer NOT NULL DEFAULT 0,
  CONSTRAINT "tags_org_name_key" UNIQUE ("org_id", "name")
);
-- strata:break
CREATE TABLE "project_tags" (
  "project_id" text NOT NULL,
  "tag_id" text NOT NULL,
  "org_id" integer NOT NULL,
  PRIMARY KEY ("project_id", "tag_id"),
  CONSTRAINT "project_tags_project_id_fkey" FOREIGN KEY ("project_id") REFERENCES "projects" ("id") ON DELETE CASCADE,
  CONSTRAINT "project_tags_tag_id_fkey" FOREIGN KEY ("tag_id") REFERENCES "tags" ("id") ON DELETE CASCADE
);
-- strata:break
CREATE TABLE "events" (
  "name" text NOT NULL,
  "at" text NOT NULL
);
-- strata:break
CREATE INDEX "customers_created_idx" ON "customers" ("created_at");
