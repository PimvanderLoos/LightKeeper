/** Browser regression for layout changes, blur-before-click copying, invalid inputs and mobile overflow. */
import {chromium} from 'playwright';
import assert from 'node:assert/strict';

const browser = await chromium.launch({headless: true});
try {
    const context = await browser.newContext({viewport: {width: 1440, height: 1000},
        permissions: ['clipboard-read', 'clipboard-write']});
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(process.env.LK_SITE_URL || 'http://127.0.0.1:8765/setup.html');
    await page.locator('#setup-output textarea').first().waitFor();
    assert.equal(await page.locator('#setup-output textarea').count(), 3);
    assert.match(await page.locator('#setup-output textarea').first().inputValue(), /<goal>prepare-server<\/goal>/);
    await page.locator('#layout').selectOption('reactor');
    await page.locator('#groupId').fill('org.example');
    await page.locator('#artifactId').fill('great-plugin');
    await page.locator('#e2eArtifactId').fill('plugin-tests');
    assert.equal(await page.locator('#setup-output textarea').count(), 4);
    const dependency = await page.locator('#setup-output textarea').nth(1).inputValue();
    assert.match(dependency, /<groupId>org.example<\/groupId>/);
    assert.match(dependency, /<artifactId>great-plugin<\/artifactId>/);
    // Click directly after editing: blur must not replace the button before its click handler runs.
    await page.getByRole('button', {name: 'Copy Run from the reactor root (selects upstream producers)', exact: true}).click();
    await page.waitForFunction(() => document.querySelector('#setup-status').textContent.startsWith('Copied'));
    assert.equal(await page.evaluate(() => navigator.clipboard.readText()),
        'mvn -pl :plugin-tests -am lightkeeper:doctor\nmvn -pl :plugin-tests -am verify');
    await page.locator('#artifactId').fill('<script>unsafe</script>');
    assert.equal(await page.locator('#setup-output textarea').count(), 0);
    assert.match(await page.locator('#setup-status').innerText(), /valid Maven coordinates/);
    await page.locator('#artifactId').fill('great-plugin');
    assert.equal(await page.locator('#setup-output textarea').count(), 4);
    await page.setViewportSize({width: 390, height: 844});
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'Mobile overflow');

    await page.goto(new URL('index.html', page.url()).href);
    await page.getByRole('link', {name: 'Add LightKeeper to your plugin'}).click();
    assert.equal(new URL(page.url()).hash, '#add-to-your-plugin');
    assert.equal(await page.locator('#configure details[open]').count(), 0);
    assert.equal(await page.locator('#maven-plugin details[open]').count(), 0);
    await page.locator('#single-module summary').click();
    await page.getByRole('button', {name: 'Copy single-module LightKeeper plugin'}).click();
    const single = await page.evaluate(() => navigator.clipboard.readText());
    assert.match(single, /<goal>lock-build<\/goal>\s*<goal>prepare-server<\/goal>/);
    await page.locator('#single-module summary').click();
    await page.locator('#multi-module summary').click();
    await page.getByRole('button', {name: 'Copy parent LightKeeper plugin'}).click();
    const parent = await page.evaluate(() => navigator.clipboard.readText());
    assert.match(parent, /<goal>lock-build<\/goal>/);
    assert.doesNotMatch(parent, /prepare-server/);
    await page.getByRole('button', {name: 'Copy test dependency on the plugin module'}).click();
    const pluginDependency = await page.evaluate(() => navigator.clipboard.readText());
    assert.match(pluginDependency, /<artifactId>packager<\/artifactId>/);
    assert.match(pluginDependency, /<scope>test<\/scope>/);
    await page.getByRole('button', {name: 'Copy test module LightKeeper plugin'}).click();
    const preparation = await page.evaluate(() => navigator.clipboard.readText());
    assert.match(preparation, /<goal>prepare-server<\/goal>/);
    assert.match(preparation, /<pluginUnderTest>\s*<artifactId>packager<\/artifactId>/);
    assert.doesNotMatch(preparation, /lock-build/);
    await page.getByText('Testing on multiple server types', {exact: true}).click();
    await page.getByRole('button', {name: 'Copy Run tests on Paper and Spigot'}).click();
    assert.equal(await page.evaluate(() => navigator.clipboard.readText()),
        'mvn verify -Dlightkeeper.serverType=paper\nmvn verify -Dlightkeeper.serverType=spigot');
    await page.getByText('Install additional plugins', {exact: true}).click();
    await page.getByRole('button', {name: 'Copy Vault download and checksum'}).click();
    const vault = await page.evaluate(() => navigator.clipboard.readText());
    assert.match(vault, /^<plugins>\s*<plugin>/);
    assert.doesNotMatch(vault, /pluginUnderTest/);
    assert.match(vault, /<sha256>[a-f0-9]{64}<\/sha256>/);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'Getting Started overflow');

    await page.getByRole('link', {name: 'Run tests on GitHub Actions and cache server downloads'}).click();
    await page.getByRole('button', {name: 'Copy GitHub Actions workflow'}).click();
    const workflow = await page.evaluate(() => navigator.clipboard.readText());
    assert.ok(workflow.includes('GITHUB_TOKEN: ${{ github.token }}'));
    assert.match(workflow, /cache: maven/);
    await page.locator('#separate-cache summary').click();
    await page.getByRole('button', {name: 'Copy separate LightKeeper cache steps'}).click();
    const cache = await page.evaluate(() => navigator.clipboard.readText());
    assert.ok(cache.startsWith('      - name:'), 'Preserve step indentation when pasting under jobs.test.steps');
    assert.ok(cache.includes('>> "$GITHUB_OUTPUT"'));
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'GitHub Actions overflow');
    assert.deepEqual(errors, []);
    await context.close();
    console.log('PASS Chromium: both layouts, copy after input blur, invalid input/recovery, mobile quickstart, Vault and workflow copy');
} finally {
    await browser.close();
}
