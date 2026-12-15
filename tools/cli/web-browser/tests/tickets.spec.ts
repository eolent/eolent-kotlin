// The browser check of the web project of a generated Kotlin application (tools/cli/check-web-browser.sh): the web
// project made with `eolent web add --auth own`, the screens of `module add TimeTracking --entity Project --ui` and
// `entity add Ticket ... --field projectId:guid:ref=Project --ui` (with a lookup Priority and a child Comment), its Vite
// development server, and the host running with the dev profile on PostgreSQL (the seeded tenant and its administrator).
// The application's name (APP_NAME, the tenant's name too) and the administrator's address (ADMIN_EMAIL) come from the
// script; the module and its entities are the ones above. The names it relies on come from the generator of
// `@eolent/web` (the comments section's `#ticket-new-comment-body`, its "New comment" button and "Comments" table);
// the CI step that generates the module greps for the section's mount in the ticket page, so a rename shows up there.
//
// The generated host signs its own tokens but has no login: the web project's README says the application writes it
// (POST /api/v1/login answering { token }). Until it does, the browser's login call is answered here with the token the
// host printed for the seeded administrator (DEV TOKEN), so the person still signs in through the generated form and
// every other call goes to the host with that token.
import { expect, test } from "@playwright/test";
import type { Page } from "@playwright/test";

const env = (name: string): string => {
  const value = process.env[name];
  if (value === undefined || value === "") {
    throw new Error(`The environment variable ${name} is not set: run these tests with tools/cli/check-web-browser.sh.`);
  }
  return value;
};

async function signIn(page: Page, answer: { status: number; body: unknown }): Promise<void> {
  await page.route("**/api/v1/login", (route) => route.fulfill({ status: answer.status, json: answer.body }));
  await page.goto("/");
  await page.getByLabel("E-mail address").fill(env("ADMIN_EMAIL"));
  await page.getByLabel("Password").fill("the application's own login checks it");
  await page.getByRole("button", { name: /sign in/i }).click();
}

const signInAsAdministrator = (page: Page): Promise<void> => signIn(page, { status: 200, body: { token: env("DEV_TOKEN"), email: env("ADMIN_EMAIL") } });

// Serial on purpose: the ticket test picks the project that the project test creates.
test.describe.configure({ mode: "serial" });

test("a refused login does not sign in", async ({ page }) => {
  await signIn(page, { status: 401, body: { title: "The e-mail address or the password is not right.", status: 401 } });
  await expect(page.getByText("The e-mail address or the password is not right.")).toBeVisible();
  await expect(page.getByRole("link", { name: "Projects" })).toHaveCount(0);
});

test("the administrator sees the tenant and the module's menu", async ({ page }) => {
  await signInAsAdministrator(page);
  // The menu and the tenant's name come from the host (GET /api/v1/me/access), with the token of the seeded administrator.
  await expect(page.getByRole("link", { name: "Projects" }).first()).toBeVisible();
  await expect(page.getByRole("link", { name: "Tickets" }).first()).toBeVisible();
  await expect(page.getByRole("banner")).toContainText(env("APP_NAME"));
});

test("the administrator creates a project and finds it again after a reload", async ({ page }) => {
  await signInAsAdministrator(page);
  await page.getByRole("link", { name: "Projects" }).first().click();
  await expect(page).toHaveURL(/\/projects$/);
  await page.getByRole("button", { name: "New project" }).first().click();
  const dialog = page.getByRole("dialog");
  // An empty required field sends nothing and says so under the field.
  let creates = 0;
  page.on("request", (request) => {
    if (request.method() === "POST" && new URL(request.url()).pathname === "/api/v1/projects") {
      creates += 1;
    }
  });
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  await expect(dialog.getByLabel(/^Name/)).toHaveAttribute("aria-invalid", "true");
  await page.waitForTimeout(1000);
  expect(creates).toBe(0);
  await dialog.getByLabel(/^Name/).fill("First project");
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  await expect(page.getByRole("heading", { name: "First project" })).toBeVisible();
  await expect(page).toHaveURL(/\/projects\/[0-9a-f-]{36}$/);
  expect(creates).toBe(1);
  // A reload keeps the session and opens the same record from the host's database.
  await page.reload();
  await expect(page.getByRole("heading", { name: "First project" })).toBeVisible();
});

test("the administrator creates a ticket by choosing its project in the picker", async ({ page }) => {
  await signInAsAdministrator(page);
  await page.getByRole("link", { name: "Tickets" }).first().click();
  await expect(page).toHaveURL(/\/tickets$/);
  await page.getByRole("button", { name: "New ticket" }).first().click();
  const dialog = page.getByRole("dialog");
  let body = "";
  page.on("request", (request) => {
    if (request.method() === "POST" && new URL(request.url()).pathname === "/api/v1/tickets") {
      body = request.postData() ?? "";
    }
  });
  await dialog.getByLabel(/^Title/).fill("First ticket");
  await dialog.getByLabel(/^Estimate/).fill("4");
  const picker = dialog.getByRole("combobox", { name: /^Project/ });
  await picker.click();
  // The matches come from the host's search of the projects' list (q), not from a list the page already had.
  const search = page.waitForRequest((request) => {
    const url = new URL(request.url());
    return request.method() === "GET" && url.pathname === "/api/v1/projects" && url.searchParams.get("q") === "First";
  });
  await picker.fill("First");
  await search;
  await page.getByRole("option", { name: "First project" }).click();
  await expect(picker).toHaveValue("First project");
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  await expect(page.getByRole("heading", { name: "First ticket" })).toBeVisible();
  await expect(page).toHaveURL(/\/tickets\/[0-9a-f-]{36}$/);
  const sent = JSON.parse(body) as { projectId: string; estimate: number; status: string };
  expect(sent.projectId).toMatch(/^[0-9a-f-]{36}$/);
  expect(sent.estimate).toBe(4);
  // The status is a select of its values, starting at the default.
  expect(sent.status).toBe("Open");
  // The detail reads the project by its id and names it: in the picker of its form (an earlier kit), or as a link to the
  // project (a later kit, where the open record is text until Edit).
  await page.reload();
  const open = page.getByRole("region", { name: "First ticket", exact: true });
  await expect(open).toBeVisible();
  const chosen = open.getByRole("combobox", { name: /^Project/ });
  await expect(chosen.or(open.getByRole("link", { name: "First project", exact: true }))).toBeVisible();
  if (await chosen.isVisible()) {
    await expect(chosen).toHaveValue("First project");
  }
  // The ticket's comments are a section of its page: a comment added there belongs to this ticket.
  await page.locator("#ticket-new-comment-body").fill("A first comment");
  await page.getByRole("button", { name: "New comment" }).click();
  await expect(page.getByRole("table", { name: "Comments" })).toContainText("A first comment");
});

test("the audit log shows the project's creation", async ({ page }) => {
  await signInAsAdministrator(page);
  await page.getByRole("link", { name: "Audit log" }).first().click();
  await expect(page.getByRole("heading", { name: "Audit log" })).toBeVisible();
  await expect(page.getByRole("row").filter({ hasText: "timeTrackingProjectsCreate" }).first()).toBeVisible();
});
