const { chromium } = require('playwright');
const path = require('path');
const os = require('os');
const fs = require('fs');

const SCREENSHOT_DIR = path.join(os.homedir(), 'Documents', 'claude');
const secretsPath = path.join(__dirname, 'secrets.properties');
const local = fs.existsSync(secretsPath) ? fs.readFileSync(secretsPath, 'utf8').split(/\r?\n/) : [];
function credential(name) {
    const line = local.find(entry => entry.startsWith(name + '='));
    const value = process.env[name] ?? line?.slice(name.length + 1);
    if (!value) throw new Error('Missing ' + name);
    return value;
}
const EMAIL = credential('RUMBLE_EMAIL');
const PASSWORD = credential('RUMBLE_PASSWORD');

const VIDEO_PATH  = process.argv[2];
const TITLE       = process.argv[3] || 'Amazing Facts';
const DESCRIPTION = process.argv[4] || '';

if (!VIDEO_PATH) {
    console.error('Usage: node rumble-upload.js <video-path> <title> <description>');
    process.exit(1);
}

async function ss(page, name) {
    try {
        await page.screenshot({ path: path.join(SCREENSHOT_DIR, `rumble-${name}.png`), fullPage: true });
        console.error(`[screenshot] rumble-${name}`);
    } catch {}
}

async function dumpHtml(page, name) {
    try {
        const html = await page.content();
        fs.writeFileSync(`/tmp/rumble-${name}.html`, html);
        console.error(`[html] dumped /tmp/rumble-${name}.html`);
    } catch {}
}

async function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

async function dismissCookies(page) {
    try {
        await page.getByRole('button', { name: 'Accept All' }).click({ timeout: 3000 });
        console.error('Cookie dismissed');
        await sleep(800);
    } catch {}
}

(async () => {
    const browser = await chromium.launch({ headless: false, args: ['--start-maximized'] });
    const context = await browser.newContext({ viewport: null, locale: 'en-US' });
    const page = await context.newPage();

    try {
        // --- Login ---
        console.error('Logging in to Rumble...');
        await page.goto('https://rumble.com/login', { waitUntil: 'domcontentloaded', timeout: 30000 });
        await sleep(2000);
        await dismissCookies(page);

        await page.locator('input[name="username"]').fill(EMAIL);
        await page.locator('input[name="password"]').fill(PASSWORD);
        await page.locator('input[name="password"]').press('Enter');
        await sleep(3000);
        console.error('URL after login:', page.url());

        // --- Upload page ---
        await page.goto('https://rumble.com/upload.php', { waitUntil: 'domcontentloaded', timeout: 30000 });
        await sleep(2000);
        await dismissCookies(page);

        // --- Set video file ---
        console.error('Setting video file:', VIDEO_PATH);
        await page.locator('input[type="file"]').first().setInputFiles(VIDEO_PATH);
        await sleep(1500);

        // --- Fill title ---
        await page.locator('input[name="title"]').fill(TITLE, { timeout: 5000 });
        console.error('Title filled');

        // --- Fill description ---
        await page.locator('textarea[name="description"]').fill(
            DESCRIPTION + '\n\n#shorts #facts #didyouknow #fyp', { timeout: 5000 });
        console.error('Description filled');

        // --- Primary category: Entertainment (data-value=15) ---
        await page.locator('input[name="primary-category"]').click({ timeout: 5000 });
        await sleep(400);
        await page.locator('.select-option[data-value="15"]').first().click({ timeout: 3000 });
        console.error('Primary category: Entertainment');

        // --- Secondary category: Education (data-value=142) ---
        await page.locator('input[name="secondary-category"]').click({ timeout: 5000 });
        await sleep(400);
        await page.locator('.select-option[data-value="142"]').click({ timeout: 3000 });
        console.error('Secondary category: Education');

        // --- Click Upload (form1 submit) ---
        await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
        await sleep(500);
        await dismissCookies(page);
        await page.evaluate(() => document.getElementById('submitForm').click());
        console.error('Upload button clicked');
        await ss(page, 'after-submit-click');

        // --- Form 2: Licensing + Terms ---
        console.error('Waiting for licensing page...');
        await page.waitForSelector('#submitForm2', { visible: true, timeout: 30000 });
        await sleep(2000);
        console.error('Licensing page appeared');
        await dumpHtml(page, 'form2');
        await ss(page, 'form2');

        // Select channel via JS (radio inputs are visually hidden)
        await page.evaluate(() => {
            const el = document.getElementById('channelId_0');
            if (el) el.click();
        });
        console.error('Channel selected: Mr');
        await sleep(300);

        // Rumble Only license (non-exclusive, crcval=6)
        await page.locator('a[crcval="6"]').click({ force: true, timeout: 5000 });
        console.error('License: Rumble Only selected');
        await sleep(300);

        // Tick both required checkboxes via JS (inputs are visually hidden)
        await page.evaluate(() => {
            document.querySelector('label[for="crights"]').click();
            document.querySelector('label[for="cterms"]').click();
        });
        console.error('Terms checkboxes ticked');

        await ss(page, 'form2-ready');

        // Submit form2
        await page.evaluate(() => document.getElementById('submitForm2').click());
        console.error('form2 submitted');

        // --- Wait for form3 (success) or error ---
        console.error('Waiting for upload confirmation...');
        await sleep(5000);
        await dumpHtml(page, 'form3');
        await ss(page, 'final');

        // Check for errors first
        const errMsg = await page.evaluate(() => {
            const e = document.getElementById('error_files_2') || document.getElementById('error_form_2');
            return e && e.style.display !== 'none' ? e.innerText.trim() : null;
        });
        if (errMsg) throw new Error('Rumble rejected upload: ' + errMsg);

        // Get video URL from form3 success state
        const videoHref = await page.locator('#view a.round-button').getAttribute('href', { timeout: 10000 });
        const videoUrl = 'https://rumble.com' + videoHref;
        console.error('=== VIDEO UPLOADED: ' + videoUrl + ' ===');
        console.log('RUMBLE_URL:' + videoUrl);

    } catch (err) {
        console.error('FATAL:', err.message);
        await dumpHtml(page, 'error');
        await ss(page, 'error').catch(() => {});
        process.exit(1);
    } finally {
        await browser.close();
    }
})();
