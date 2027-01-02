// The browser check of generated screens: the application of tools/cli/check-generated-screens.sh, its host and a PostgreSQL. The token of the person is added to every request, as the proxy in front of such an
// application does. Every test also fails on an answer of the host that a person would see as a failure (403 or 500 and up), and on an error that the page throws.
import { expect, test as base } from "@playwright/test";
import type { Locator, Page } from "@playwright/test";
import { workbook } from "./xlsx";

const env = (name: string): string => {
  const value = process.env[name];
  if (value === undefined || value === "") {
    throw new Error(`The environment variable ${name} is not set: run these tests with tools/cli/check-generated-screens.sh.`);
  }
  return value;
};

function watched(token: string) {
  return async ({ browser, baseURL, locale }: { browser: import("@playwright/test").Browser; baseURL: string | undefined; locale: string | undefined }, use: (page: Page) => Promise<void>): Promise<void> => {
    const context = await browser.newContext({ baseURL, locale, extraHTTPHeaders: { Authorization: `Bearer ${env(token)}` } });
    const page = await context.newPage();
    const failures: string[] = [];
    page.on("pageerror", (error) => failures.push(`page error: ${error.message}`));
    page.on("response", (response) => {
      if (response.status() === 403 || response.status() >= 500) {
        failures.push(`${String(response.status())} ${response.request().method()} ${new URL(response.url()).pathname}`);
      }
    });
    await use(page);
    await context.close();
    expect(failures).toEqual([]);
  };
}

const test = base.extend<{ admin: Page; reader: Page }>({ admin: watched("ADMIN_TOKEN"), reader: watched("READER_TOKEN") });
test.describe.configure({ mode: "serial" });

const summary = "First line of the summary.\nSecond line, with <angle> & quotes \"x\".";
const record = (page: Page, name: string): Locator => page.getByRole("region", { name, exact: true });
const row = (page: Page, name: string): Locator => page.getByRole("cell", { name, exact: true });

async function newProject(page: Page, name: string, code: string): Promise<void> {
  await page.goto("/projects");
  await page.getByRole("button", { name: "New project" }).first().click();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel("Name", { exact: true }).fill(name);
  await dialog.getByLabel("Code", { exact: true }).fill(code);
  await dialog.getByLabel("Priority", { exact: true }).selectOption({ label: "Low" });
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  await expect(record(page, name)).toBeVisible();
}

test("create: required fields, long text, a group, a lookup and a reload", async ({ admin: page }) => {
  await page.goto("/projects");
  await page.getByRole("button", { name: "New project" }).first().click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  await expect(dialog.getByText("This field is required.")).toHaveCount(3);
  await expect(dialog.getByRole("region", { name: "Address" }).getByLabel("City", { exact: true })).toBeVisible();
  await dialog.getByLabel("Name", { exact: true }).fill("Harbour");
  await dialog.getByLabel("Code", { exact: true }).fill("HAR");
  await dialog.getByLabel("Summary", { exact: true }).fill(summary);
  await dialog.getByLabel("Priority", { exact: true }).selectOption({ label: "Very urgent" });
  await dialog.getByLabel("City", { exact: true }).fill("Brno");
  await dialog.getByLabel("Budget", { exact: true }).fill("1250.50");
  await dialog.getByLabel("Due", { exact: true }).fill("2027-03-04");
  await dialog.getByLabel("Billable", { exact: true }).check();
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  await expect(record(page, "Harbour")).toBeVisible();
  await page.reload();
  // The lines of a long text stay lines.
  await expect.poll(() => record(page, "Harbour").getByRole("definition").filter({ hasText: "Second line, with <angle> & quotes" }).innerText()).toContain("summary.\nSecond line");
  await expect(record(page, "Harbour")).toContainText("Very urgent");
  await expect(record(page, "Harbour")).toContainText("Brno");
  await expect(page.getByRole("columnheader", { name: /Summary/ })).toHaveCount(0);
});

test("a taken code is said on the form", async ({ admin: page }) => {
  await page.goto("/projects");
  await page.getByRole("button", { name: "New project" }).first().click();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel("Name", { exact: true }).fill("Second harbour");
  await dialog.getByLabel("Code", { exact: true }).fill("HAR");
  await dialog.getByLabel("Priority", { exact: true }).selectOption({ label: "Low" });
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  // The key of the import (import add) has its own error, 409 Work.Projects.codeTaken, and the form shows what the host says.
  await expect(dialog.getByRole("alert")).toContainText("This code is taken");
  await expect(dialog.getByRole("alert")).toContainText("Another Project has the code HAR.");
});

test("edit and save", async ({ admin: page }) => {
  await page.goto("/projects");
  await page.getByRole("link", { name: "Harbour", exact: true }).click();
  const open = record(page, "Harbour");
  await open.getByRole("button", { name: "Edit", exact: true }).click();
  await expect(open.getByLabel("Summary", { exact: true })).toHaveValue(summary);
  await open.getByLabel("Summary", { exact: true }).fill(`${summary}\nThird line.`);
  await open.getByLabel("City", { exact: true }).fill("Praha");
  await open.getByLabel("Status", { exact: true }).selectOption({ label: "Done" });
  await open.getByRole("button", { name: "Save", exact: true }).click();
  await expect(open.getByRole("button", { name: "Edit", exact: true })).toBeVisible();
  await page.reload();
  await expect(open).toContainText("Third line.");
  await expect(open).toContainText("Praha");
  await expect(open).toContainText("Done");
});

test("the order of a lookup is the order of its select", async ({ admin: page }) => {
  await page.goto("/priorities");
  await page.getByRole("link", { name: "Very urgent", exact: true }).click();
  const open = record(page, "Very urgent");
  await open.getByRole("button", { name: "Edit", exact: true }).click();
  await open.getByLabel(/^Sort ?order$/i).fill("1");
  await open.getByRole("button", { name: "Save", exact: true }).click();
  await expect(open.getByRole("button", { name: "Edit", exact: true })).toBeVisible();
  await page.goto("/projects");
  await page.getByRole("button", { name: "New project" }).first().click();
  const options = page.getByRole("dialog").getByLabel("Priority", { exact: true }).locator("option:not([value=''])");
  await expect(options).toHaveText(["Very urgent", "Low", "Normal"]);
});

test("a child section: add, remove, Undo", async ({ admin: page }) => {
  await page.goto("/projects");
  await page.getByRole("link", { name: "Harbour", exact: true }).click();
  const open = record(page, "Harbour");
  await open.getByLabel("Name", { exact: true }).fill("Survey the quay");
  await open.getByLabel("Notes", { exact: true }).fill("At low tide.\nBring boots.");
  await open.getByRole("button", { name: "New activity" }).click();
  const table = page.getByRole("table", { name: "Activities" });
  await expect(table.getByRole("link", { name: "Survey the quay" })).toBeVisible();
  await table.getByRole("row", { name: /Survey the quay/ }).getByRole("button", { name: "Remove" }).click();
  // The section of a parent asks first.
  await page.getByRole("button", { name: "Remove activity" }).click();
  await expect(table.getByRole("link", { name: "Survey the quay" })).toHaveCount(0);
  await page.getByRole("button", { name: "Undo" }).click();
  await expect(table.getByRole("link", { name: "Survey the quay" })).toBeVisible();
});

test("remove a record, Undo, remove again and find it under Deleted", async ({ admin: page }) => {
  await newProject(page, "Short lived", "SHO");
  await record(page, "Short lived").getByRole("button", { name: "Remove", exact: true }).click();
  await expect(row(page, "Short lived")).toHaveCount(0);
  await page.getByRole("button", { name: "Undo" }).click();
  await expect(row(page, "Short lived")).toBeVisible();
  await page.getByRole("link", { name: "Short lived", exact: true }).click();
  await record(page, "Short lived").getByRole("button", { name: "Remove", exact: true }).click();
  await expect(row(page, "Short lived")).toHaveCount(0);
  await page.getByRole("radio", { name: "Deleted" }).or(page.getByRole("button", { name: "Deleted", exact: true })).or(page.getByRole("tab", { name: "Deleted" })).click();
  await expect(page.getByRole("link", { name: "Short lived", exact: true })).toBeVisible();
});

test("import a small file: a wrong row stops it, a right file creates the rows", async ({ admin: page }) => {
  const header = ["Name", "Code", "Status", "Priority", "Summary"];
  await page.goto("/projects");
  await page.getByRole("button", { name: "Import from Excel" }).click();
  const dialog = page.getByRole("dialog");
  const choose = async (rows: string[][]): Promise<void> => {
    await dialog.locator('input[type="file"]').setInputFiles({ name: "projects.xlsx", mimeType: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", buffer: workbook([header, ...rows]) });
  };
  await choose([["Imported one", "IM1", "Open", "No such priority", ""]]);
  await expect(dialog.getByText(/row is wrong/)).toBeVisible();
  await choose([
    ["Imported one", "IM1", "Open", "Low", "Line one\nLine two"],
    ["Imported two", "IM2", "Done", "Normal", ""],
    ["Harbour again", "HAR", "Open", "Low", ""],
  ]);
  await expect(dialog.getByText("2 records will be created.")).toBeVisible();
  await dialog.getByRole("button", { name: "Import 2 records" }).click();
  await expect(dialog.getByText("2 records were created.")).toBeVisible();
  await dialog.getByRole("button", { name: "Close" }).last().click();
  await expect(row(page, "Imported two")).toBeVisible();
});

test("a department-owned record names its department", async ({ admin: page }) => {
  await page.goto("/dossiers");
  await page.getByRole("button", { name: "New dossier" }).first().click();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel("Name", { exact: true }).fill("Quay papers");
  await dialog.getByLabel("Department", { exact: true }).selectOption({ label: "Sales" });
  await dialog.getByRole("button", { name: "Create", exact: true }).click();
  await expect(record(page, "Quay papers")).toContainText("Sales");
  await page.goto("/dossiers");
  await expect(page.getByRole("cell", { name: "Sales", exact: true })).toBeVisible();
});

test("a person who may only read sees no button that changes anything", async ({ reader: page }) => {
  const forbidden = /^(New |Edit$|Save$|Remove|Restore|Purge|Import|Add)/;
  for (const [path, name] of [["/projects", "Harbour"], ["/activities", "Survey the quay"], ["/dossiers", "Quay papers"], ["/priorities", "Low"]] as const) {
    await page.goto(path);
    await expect(page.getByRole("link", { name, exact: true })).toBeVisible();
    await page.getByRole("link", { name, exact: true }).click();
    await expect(record(page, name)).toBeVisible();
    await page.waitForLoadState("networkidle");
    await expect(page.getByRole("button", { name: forbidden })).toHaveCount(0);
    await expect(page.getByRole("radio", { name: "Deleted" }).or(page.getByRole("button", { name: "Deleted", exact: true }))).toHaveCount(0);
  }
  await expect(page.getByRole("link", { name: "Users" })).toHaveCount(0);
});
