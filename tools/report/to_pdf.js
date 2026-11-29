// Print report HTML files to A4 PDF with Chromium (Playwright).
// Usage: node tools/report/to_pdf.js in.html out.pdf [in2.html out2.pdf ...]
const { chromium } = require('playwright');
const path = require('path');

(async () => {
  const args = process.argv.slice(2);
  const browser = await chromium.launch();
  const page = await browser.newPage();
  await page.emulateMedia({ colorScheme: 'light', media: 'print' });
  for (let i = 0; i + 1 < args.length; i += 2) {
    await page.goto('file://' + path.resolve(args[i]), { waitUntil: 'networkidle' });
    await page.evaluate(() => document.fonts.ready);
    await page.pdf({
      path: args[i + 1], format: 'A4', printBackground: true,
      margin: { top: '16mm', bottom: '16mm', left: '15mm', right: '15mm' },
      displayHeaderFooter: true, headerTemplate: '<span></span>',
      footerTemplate: '<div style="font-size:8px;width:100%;text-align:center;color:#888"><span class="pageNumber"></span> / <span class="totalPages"></span></div>',
    });
    console.log('wrote', args[i + 1]);
  }
  await browser.close();
})();
