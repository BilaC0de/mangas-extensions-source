// Reads the rendered series details and triggers its controls on request.
(action) => {
    const main = document.querySelector('main');
    const h1 = main && main.querySelector('h1');
    if (!h1) return null;

    const text = (el) => (el ? el.textContent.trim() : '');
    // Labels in the site's two languages
    const labels = {
        rating: ['Rating', 'Note'],
        chapters: ['Chapters', 'Chapitres'],
        accountRequired: ['Account required', 'Compte requis'],
    };
    const links = (el, selector) => (el ? [...new Set([...el.querySelectorAll(selector)].map(text).filter(Boolean))] : []);

    // Synopsis and Information tabs, above the open panel
    const oldTab = [...main.querySelectorAll('div > button:first-child + button:last-child')].find((button) =>
        button.parentElement.nextElementSibling?.matches('p, div'),
    );
    const tabGroup = oldTab?.parentElement ??
        [...main.querySelectorAll('div')].find(
            (group) => group.querySelectorAll('button').length === 2 && group.nextElementSibling?.matches('p, div'),
        );
    const tabs = oldTab ?? tabGroup?.querySelector('button:last-of-type');
    const panel = tabGroup?.nextElementSibling;
    const fields = [...main.querySelectorAll('div > span:first-child + span')];
    const field = (names) => fields.find((value) => names.includes(text(value.previousElementSibling)));
    const infoRows = panel?.matches('div')
        ? [...panel.children].filter((row) => row.matches('div') && row.children.length >= 2)
        : [];
    const infoValues = infoRows.map((row) => row.children[1]);
    const altTitles = infoValues[0];
    const status = text(infoValues[4]?.querySelector('button'))?.toLowerCase();
    const statusCodes = {
        ongoing: 'ongoing',
        'en cours': 'ongoing',
        upcoming: 'upcoming',
        'à venir': 'upcoming',
        finished: 'finished',
        completed: 'finished',
        terminée: 'finished',
        dropped: 'dropped',
        abandonnée: 'dropped',
        onhold: 'onhold',
        'on hold': 'onhold',
        'en pause': 'onhold',
    };
    const info = infoRows.length >= 5
        ? {
              altTitles: altTitles ? [...altTitles.children].filter((span) => !span.ariaHidden).map(text) : [],
              author: links(infoValues[1], 'button'),
              artist: links(infoValues[2], 'button'),
              year: text(infoValues[3]) || null,
              status: statusCodes[status] || null,
              genres: links(infoValues[5], 'button'),
          }
        : null;

    // Chapter rows: links holding a name block and a views/age block
    const rows = [...main.querySelectorAll('a[href*="/chapter/"]')].filter(
        (row) => row.children.length >= 2 && row.lastElementChild.children.length >= 2,
    );
    const chapterSection = rows[0]?.parentElement?.parentElement;
    const pagination = chapterSection?.lastElementChild;
    const pagerButtons = pagination?.querySelectorAll('button');
    const nextButton = pagination?.querySelector('div > button:last-child') ?? pagerButtons?.[pagerButtons.length - 1];

    if (action === 'info') {
        if (!tabs) return { clicked: false };
        tabs.click();
        return { clicked: true };
    }
    if (action === 'next') {
        if (!nextButton || nextButton.disabled) return { clicked: false };
        nextButton.click();
        return { clicked: true };
    }

    return {
        url: location.pathname,
        title: text(h1),
        cover:
            [...main.querySelectorAll('img')].find((img) => img.alt === text(h1))?.src ??
            main.querySelector('video[poster]')?.poster ??
            null,
        synopsis: panel?.matches('p') ? panel.innerText.trim() : null,
        info,
        infoTab: Boolean(tabs && !info),
        types: links(main, 'a[href*="include_types="]'),
        teams: links(main, 'a[href^="/team/"]'),
        rating: text(field(labels.rating)) || null,
        chapterCount: field(labels.chapters) ? Number(text(field(labels.chapters)).replace(/\D/g, '')) : null,
        chapters: rows.map((row) => {
            const parts = row.children;
            const nameBox = parts[parts.length - 2];
            return {
                path: row.getAttribute('href'),
                name: text(nameBox.querySelector('div > span')),
                title: text(nameBox.querySelector('span[title]')) || null,
                premium: Boolean(row.querySelector('[style*="--premium"]')),
                account: [...row.querySelectorAll('span')].some((span) => labels.accountRequired.includes(text(span))),
                age: text(parts[parts.length - 1].lastElementChild) || null,
            };
        }),
        next: Boolean(nextButton && !nextButton.disabled),
    };
}
