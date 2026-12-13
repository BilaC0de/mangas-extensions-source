// The series cards and page numbers the library page renders.
(settleMs) => {
    const main = document.querySelector('main');
    if (!main) return null;

    const covers = new Map();
    const titles = new Map();
    for (const link of main.querySelectorAll('a[href^="/serie/"]:not([href*="/chapter/"])')) {
        const path = link.getAttribute('href');
        // Animated covers are videos with a poster
        const img = link.querySelector('img');
        const video = link.querySelector('video[poster]');
        if (img || video) covers.set(path, img ? img.src : video.poster);
        else if (link.textContent.trim()) titles.set(path, link.textContent.trim());
    }
    const items = [...titles].filter(([path]) => covers.has(path)).map(([path, title]) => ({ path, title, cover: covers.get(path) }));

    const goTo = main.querySelector('input[inputmode="numeric"]');
    const pager = goTo?.parentElement?.parentElement;
    const buttons = pager?.querySelectorAll('button');
    const nextButton = pager?.querySelector('div > button:last-child') ?? buttons?.[buttons.length - 1];
    const last = pager && Number(pager.textContent.match(/\/\s*(\d+)/)?.[1]);
    const page = goTo && Number(goTo.value);
    // Filtered listings may not expose the page count consistently, so trust the next control first.
    const hasNextPage = nextButton
        ? !nextButton.disabled && nextButton.getAttribute('aria-disabled') !== 'true'
        : Boolean(page && last && page < last);

    // No cards and no pager: an empty result once the page has settled
    const settled = performance.now() - performance.getEntriesByType('navigation')[0].loadEventEnd > settleMs;
    if (!items.length && !settled) return null;
    return { items, hasNextPage };
}
