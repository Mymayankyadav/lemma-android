package io.github.mymayankyadav.lemma.canary;

import static io.github.mymayankyadav.lemma.canary.AppearanceInstrumentation.require;
import static io.github.mymayankyadav.lemma.canary.AppearanceInstrumentation.waitFor;

import android.graphics.Point;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.WindowInsets;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises bundled Core through the installed offline launcher's real touch controls. */
final class NativeWorkflowsInstrumentation {
    private static final String DIALOG = "dialog[open]";
    private static final String SHEET_BUTTON = DIALOG + " button";
    private static final String NAV = "nav[aria-label='Main navigation'] ";
    private static final String ACTIONS = "nav[aria-label='Page actions'] ";
    private static final String CAPTURE = "button.v7-capture[aria-label='Capture']";
    private static final String TODAY = "main[aria-label='Today']";
    private static final String ADD_MENU = "[role='menu'][aria-label='Add'] [role='menuitem']";
    private static final String BETA = "label.v7-switch-choice";
    private static final String BETA_STATE = "Array.from(document.querySelectorAll('label.v7-switch-choice'))"
        + ".find(label => label.textContent.trim() === 'Beta testing')?.querySelector('input[role=switch]')?.checked";
    private static final String QUICK_TEXT = DIALOG + " textarea[aria-label='Quick capture text']";
    private static final String QUICK_STORE = snapshot("lemma.v7.demo.quick-captures.v1", "[]");
    private static final String PRACTICE_STORE = snapshot("lemma.v6.demo.practice-topics.v1", "{}");
    private static final String TASK_STORE = snapshot("lemma.v6.demo.tasks.v1", "{}");
    private static final String MONEY_STORE = snapshot("lemma.money-demo.v1:default", "{}");

    private enum Touch { REGULAR, DISABLED_CONTROL, SYNCHRONIZED }

    private final AppearanceInstrumentation test;
    private final AppearanceActivity activity;

    NativeWorkflowsInstrumentation(AppearanceInstrumentation test, AppearanceActivity activity) {
        this.test = test;
        this.activity = activity;
    }

    void run(String flow) throws Exception {
        waitFor("bundled Today with Beta off", () -> test.truthUnchecked(
            "location.origin === " + quote(AppearanceActivity.ORIGIN) + " && " + exists(TODAY) + " && "
                + exists(CAPTURE + "[aria-haspopup='dialog']")));
        switch (flow) {
            case "study" -> study();
            case "calendar" -> calendar();
            case "inbox" -> inbox();
            case "money" -> money();
            case "quick" -> quickCapture();
            default -> throw new IllegalArgumentException("Unknown installed workflow " + flow);
        }
        test.report("NATIVE_WORKFLOW_PASS " + flow);
    }

    private void study() throws Exception {
        tap(NAV + "a[href='#/review']");
        tap("nav[aria-label='Review sections'] a[href='#/practice']");
        tap("button[aria-label='Practice Proof techniques']");
        dialog("Practice: Proof techniques");
        String events = "(" + PRACTICE_STORE + ".events ?? []).filter(row => row.topicId === 'demo-practice-1')";
        int initial = new JSONArray(test.evaluate(events)).length();
        require(initial == 0, "Expected a fresh seeded practice topic");
        String selected = DIALOG + " [role='radiogroup'] [role='radio'][aria-checked='true']";
        disabledSave();
        check("no preselected rating or receipt", "!document.querySelector(" + quote(selected) + ") && "
            + events + ".length === " + initial);
        tap(SHEET_BUTTON, "Save", Touch.DISABLED_CONTROL);
        check("blank rating tap left the sheet and receipts intact",
            exists(DIALOG) + " && !document.querySelector(" + quote(selected) + ") && " + events + ".length === " + initial);
        tap(DIALOG + " [role='radiogroup'] [role='radio']", "Good");
        await("explicit Good enabled Save", "document.querySelector(" + quote(selected)
            + ")?.textContent.trim() === 'Good' && !" + target(SHEET_BUTTON, "Save") + "?.disabled");
        tap(SHEET_BUTTON, "Save");
        await("exactly one Good practice rating", events + ".length === " + (initial + 1)
            + " && " + events + ".filter(event => event.rating === 3 && event.voidedAt === null).length === 1");
        await("practice rating sheet closed", "!" + exists(DIALOG));
        tap("button[aria-label='Manage Proof techniques']");
        await("Good in visible practice history",
            "[...document.querySelectorAll('[aria-label=\"Practice history\"] li')].filter(row => row.textContent.includes('Good')).length === 1");
        test.report("NATIVE_STUDY explicit_good blank_refused one_rating visible_history");
    }

    private void calendar() throws Exception {
        tap(NAV + "a[href='#/calendar']");
        String viewMenu = "button[aria-label^='Calendar view:']";
        String viewChoice = "[role='menu'][aria-label='Calendar view'] [role='menuitemradio']";
        for (String view : List.of("Week", "Month", "Day")) {
            tap(viewMenu);
            tap(viewChoice, view);
            await("Calendar " + view + " view", exists("main[aria-label='Calendar'][data-calendar-view='"
                + view.toLowerCase(Locale.ROOT) + "']"));
        }
        String fullActions = "button[aria-label='Calendar actions']";
        if (test.truth(exists(fullActions))) tap(fullActions);
        else tap(viewMenu);
        tap("[role='menuitem']", "Plan study tasks");
        dialog("Plan study tasks");
        await("real planner preview and days control",
            exists(DIALOG + " [aria-label='Planner preview']") + " && "
                + exists(DIALOG + " button[aria-label^='Days to plan:']"));
        tap(DIALOG + " button[aria-label^='Days to plan:']");
        tap(DIALOG + " label.v7-radio-row,[role='listbox'] [role='option']", "3 days");
        await("planner accepted three days", exists(DIALOG + " button[aria-label='Days to plan: 3 days']"));
        tap(SHEET_BUTTON, "Cancel");
        await("planner dismissed without applying", "!" + exists(DIALOG) + " && !location.hash.includes('plan=')");
        test.report("NATIVE_CALENDAR_VIEWS week month day planner_three_days preview_cancel");

        tap("nav[aria-label='Calendar sections'] a[href='#/tasks']");
        String title = "Synthetic lemma task";
        String draft = title + " tomorrow 4:17pm 45m #real";
        String field = DIALOG + " textarea[aria-label='What do you want to add?']";
        String rows = "(" + TASK_STORE + ".tasks ?? []).filter(row => row.title === " + quote(title) + ")";
        String taskRows = "Array.from(document.querySelectorAll('li[data-task-id]')).filter(row => "
            + "row.querySelector('.v7-tk-title')?.textContent.trim() === " + quote(title) + ")";
        String due = """
            (() => {
              const tomorrow = new Date();
              tomorrow.setDate(tomorrow.getDate() + 1);
              tomorrow.setHours(16, 17, 0, 0);
              return tomorrow.toISOString();
            })()
            """;
        String time = string(due);
        String zone = string("Intl.DateTimeFormat().resolvedOptions().timeZone");
        check("clean synthetic task state", rows + ".length === 0 && " + taskRows + ".length === 0");
        tap(CAPTURE);
        enter(field, draft);
        tap(DIALOG + " [role='radio']", "Task");
        tap(SHEET_BUTTON, "Add details");
        assertTaskDetails(title);
        tap(SHEET_BUTTON, "Cancel");
        await("cancel retained only the Capture draft",
            "document.querySelector(" + quote(field) + ")?.value === " + quote(draft) + " && " + rows + ".length === 0");
        tap(SHEET_BUTTON, "Add details");
        assertTaskDetails(title);
        tap(SHEET_BUTTON, "Save task");
        await("one saved scheduled task in the visible group and store",
            rows + ".length === 1 && " + rows + "[0].due.kind === 'instant' && "
            + rows + "[0].due.at === " + quote(time) + " && " + rows + "[0].estimateMinutes === 45 && "
            + rows + "[0].projectId === 'project-analysis' && " + rows + "[0].subjectId === 'subject-analysis' && "
            + taskRows + ".length === 1 && " + taskRows
            + "[0].closest('section[aria-label=\"This week\"]') !== null && "
            + taskRows + "[0].querySelector('.v7-tk-meta')?.textContent.includes('45 min')");
        tap(".v7-app-toast-action", "Undo");
        await("Undo removed task from the visible group and store", rows + ".length === 0 && " + taskRows + ".length === 0");
        reload();
        await("Undo survived document reload", "location.hash === '#/tasks' && "
            + exists("main[aria-label='Tasks'] li[data-task-id]") + " && " + rows + ".length === 0 && " + taskRows + ".length === 0");
        test.report("NATIVE_CALENDAR_TASK task_cancel one_save zone=" + zone + " due_1617 estimate_45 grouped undo_reload");
    }

    private void assertTaskDetails(String title) throws Exception {
        dialog("New task");
        await("prepopulated title, due time and estimate", "document.querySelector('dialog[open] form input')?.value === "
            + quote(title) + " && document.querySelector('dialog[open] input[aria-label=\"Due time\"]')?.value === '977'"
            + " && document.querySelector('dialog[open] input[aria-label=Estimate]')?.value === '45'");
    }

    private void inbox() throws Exception {
        String card = "article.v7-inbox-card[data-proposal]";
        String tab = "[aria-label='Proposal types']";
        String position = "document.querySelector('.v7-inbox-position')?.textContent.trim()";
        tap(ACTIONS + "a[href='#/proposals']");
        await("initial five cards and one separate plan", position + " === '1 of 5' && "
            + target(tab + " [role='tab']", "Plans 1") + " !== undefined");
        String first = string("document.querySelector(" + quote(card) + ").dataset.proposal");
        tap("[aria-label='Decide on this card'] button[aria-label='Edit']");
        dialog("Edit proposed card");
        await("existing editor offers Save and approve", target(SHEET_BUTTON, "Save and approve") + " !== undefined");
        String front = DIALOG + " textarea[placeholder='The question, definition or statement']";
        String original = string("document.querySelector(" + quote(front) + ").value");
        tap(front);
        waitForEditor(front, original);
        test.shell("input keyevent KEYCODE_MOVE_END");
        await("text cursor at the end of the selected card line",
            "document.activeElement.matches(" + quote(front) + ") && document.activeElement.selectionStart === document.activeElement.selectionEnd");
        String before = test.evaluate("({start:document.activeElement.selectionStart})");
        int at = new JSONObject(before).getInt("start");
        String insertion = " Synthetic";
        type(insertion);
        await("one exact unsaved edit in the actual card editor",
            "document.querySelector(" + quote(front) + ").value === " + quote(original.substring(0, at) + insertion + original.substring(at)));
        hideIme();
        tap(DIALOG + " button[aria-label='Close']");
        dialog("Discard changes?");
        tap(SHEET_BUTTON, "Discard changes");
        await("editor cancellation kept the same first card and all five cards",
            "!" + exists(DIALOG) + " && " + position + " === '1 of 5' && document.querySelector("
            + quote(card) + ")?.dataset.proposal === " + quote(first));

        tap("[aria-label='Decide on this card'] button[aria-label='Edit']");
        await("reopening the original editor showed the unmodified front",
            "document.querySelector(" + quote(front) + ")?.value === " + quote(original));
        tap(DIALOG + " button[aria-label='Close']");
        await("closed the unchanged proposal editor", "!" + exists(DIALOG));

        var reviewed = new HashSet<String>();
        for (int remaining = 5; remaining > 0; remaining--) {
            require(reviewed.add(string("document.querySelector(" + quote(card) + ").dataset.proposal")),
                "Inbox exposed the same card twice after a decision");
            boolean approve = remaining % 2 == 1;
            String choice = approve ? "Approve" : "Reject";
            String receipt = approve ? "Approved" : "Rejected";
            tap("[aria-label='Decide on this card'] button[aria-label=" + quote(choice) + "]");
            String toast = ".v7-app-toast:not([inert]):has(.v7-app-toast-action)";
            await("one " + receipt + " receipt", target(toast + " .v7-app-toast-text", receipt) + " !== undefined");
            tap(toast + " .v7-app-toast-close");
            await("decision settled", "!" + exists(toast));
            await("Inbox advanced after " + receipt,
                remaining == 1 ? "!" + exists(card) : position + " === '1 of " + (remaining - 1) + "'");
        }
        await("five cards reviewed and the separate plan retained",
            target("main[aria-label='Inbox'] h2", "All card proposals reviewed") + " !== undefined && "
            + target(tab + " [role='tab']", "Cards 0") + " !== undefined && "
            + target(tab + " [role='tab']", "Plans 1") + " !== undefined");
        tap("main[aria-label='Inbox'] a", "Review 1 plan");
        await("untouched plan is separately shown",
            "document.querySelectorAll('[role=tabpanel][aria-label=Plans] li.v7-inbox-plan').length === 1 && "
                + exists("[role='tabpanel'][aria-label='Plans'] a[href*='/proposals/']"));
        test.report("NATIVE_INBOX five_distinct_cards editor_cancel three_approved two_rejected one_plan_untouched");
    }

    private void money() throws Exception {
        setBeta(true);
        String cancelled = "Synthetic cancelled shop";
        String merchant = "Synthetic Lemma shop";
        String entries = "(" + MONEY_STORE + ".state?.entries ?? [])";
        String row = "a[href^='#/money/spend/e/']";
        String amount = "form.money-task-form input[name='amount']";
        String merchantField = "form.money-task-form input[name='merchantText']";

        tap(CAPTURE);
        tap(ADD_MENU, "Open Money");
        tap("button.v7-capture[aria-label='Log money']");
        enter(amount, "71");
        tap("form.money-task-form summary", "Add merchant or note");
        enter(merchantField, cancelled);
        tap("a[aria-label='Back'],button[aria-label='Back']");
        await("Money cancel returns without a ledger entry", "!document.querySelector(" + quote(amount) + ") && "
            + entries + ".every(entry => entry.merchantText !== " + quote(cancelled) + ")");
        tap("button.v7-capture[aria-label='Log money']");
        enter(amount, "120");
        tap("form.money-task-form summary", "Add merchant or note");
        enter(merchantField, merchant);
        tap("form.money-task-form button[type='submit']", "Add ₹120 spend");
        String ledger = "Array.from(document.querySelectorAll(" + quote(row) + ")).filter(row => row.textContent.includes("
            + quote(merchant) + "))";
        String saved = entries + ".filter(entry => entry.merchantText === " + quote(merchant) + ")";
        String receipt = MONEY_STORE + ".state?.mode === 'demo' && "
            + saved + ".length === 1 && " + saved + "[0].amountMinor === -12000 && "
            + saved + "[0].kind === 'expense' && " + saved + "[0].status === 'posted'";
        String value = ledger + "[0]?.querySelector('.money-entry-amount')";
        String rowReceipt = receipt + " && " + ledger + ".length === 1";
        String masked = rowReceipt + " && !!" + value + "?.querySelector('.money-mask')";
        String unmasked = rowReceipt + " && " + value + "?.textContent.trim() === '₹120'";
        try {
            await("trusted submit navigated from Log money to Spend", "location.hash === '#/money/spend'");
            await("one posted demo receipt with exact merchant and amount", receipt);
            await("initially masked matching row in the Spend ledger", masked);
        } catch (AssertionError failure) {
            String state = test.evaluate("({route:location.hash, mode:" + MONEY_STORE + ".state?.mode, matching:"
                + saved + ".map(row => ({amountMinor:row.amountMinor,kind:row.kind,status:row.status})), visibleRows:"
                + ledger + ".length, displayedAmount:" + value + "?.textContent.trim()})");
            throw new AssertionError(failure.getMessage() + " evidence=" + state, failure);
        }
        String id = string(saved + "[0].id");
        setDemoMoneyBlur(false);
        await("the same one-time expense visibly shows exactly ₹120", unmasked);
        reload();
        await("same single ledger entry after WebView reload", unmasked + " && " + saved + "[0].id === " + quote(id)
            + " && " + entries + ".every(entry => entry.merchantText !== " + quote(cancelled) + ")");
        setDemoMoneyBlur(true);
        await("the original demo privacy setting masks the same ledger row again", masked);
        setBeta(false);
        tap(CAPTURE);
        dialog("Capture");
        check("ordinary Capture provides no Beta menu or Money controls",
            "!document.querySelector('[role=menu][aria-label=Add], [aria-label=\"Money capture\"]')");
        test.report("NATIVE_MONEY opt_in draft_cancel one_demo_expense_12000 merchant ledger_reload demo_blur_restored opt_out");
    }

    private void setDemoMoneyBlur(boolean enabled) throws Exception {
        require(test.truth(MONEY_STORE + ".state?.mode === 'demo'"), "Expected only the local synthetic Money store");
        String label = "Blur amounts on open";
        String control = target("label:has(input[role='switch'])", label) + "?.querySelector('input')";
        tap("button[aria-label='Money options']");
        tap(DIALOG + " a[href='#/money/settings']", "Money settings");
        await("existing demo blur switch before change", control + "?.checked === " + !enabled);
        tap("label:has(input[role='switch'])", label);
        await("existing demo blur switch and receipt agree", control + "?.checked === " + enabled
            + " && " + MONEY_STORE + ".state?.settings.blurAmounts === " + enabled);
        tap("main.money-page button[aria-label='Back']");
        await("returned to the same Spend ledger", "location.hash === '#/money/spend'");
    }

    private void quickCapture() throws Exception {
        setBeta(true);
        openQuick();
        disabledSave();
        tap(SHEET_BUTTON, "Save", Touch.DISABLED_CONTROL);
        check("blank Quick Capture was not saved", exists(QUICK_TEXT) + " && " + QUICK_STORE + ".length === 0");
        enter(QUICK_TEXT, "Synthetic cancelled quick capture");
        tap(DIALOG + " button[aria-label='Close']");
        dialog("Discard changes?");
        tap(SHEET_BUTTON, "Discard changes");
        await("closed dirty Quick Capture without creating a row", "!" + exists(DIALOG) + " && " + QUICK_STORE + ".length === 0");

        String body = "Synthetic Android quick capture";
        openQuick();
        enter(QUICK_TEXT, body);
        tap(SHEET_BUTTON, "Save", Touch.SYNCHRONIZED);
        await("one text-only Quick Capture saved", "!" + exists(DIALOG) + " && " + QUICK_STORE + ".length === 1 && "
            + QUICK_STORE + "[0].body === " + quote(body) + " && " + QUICK_STORE + "[0].status === 'open' && "
            + QUICK_STORE + "[0].attachments.length === 0 && document.querySelector('.v7-app-toast')?.textContent.includes('Saved for sorting')");
        String id = string(QUICK_STORE + "[0].id");
        openQuick();
        waiting(body, id);
        reload();
        openQuick();
        waiting(body, id);
        tap("section[aria-label='Waiting to be sorted'] button[aria-label='Remove this quick capture']");
        await("removed the original capture", "!" + exists("section[aria-label='Waiting to be sorted']")
            + " && " + QUICK_STORE + ".length === 0");
        reload();
        openQuick();
        check("removed capture stayed absent on reload",
            "!" + exists("section[aria-label='Waiting to be sorted']") + " && " + QUICK_STORE + ".length === 0");
        test.report("NATIVE_QUICK_CAPTURE blank_refused dirty_cancel one_waiting_text no_attachments reload remove");
    }

    private void waiting(String body, String id) {
        String section = "document.querySelector('section[aria-label=\"Waiting to be sorted\"]')";
        await("visible one-item waiting queue with original exact text",
            section + "?.querySelector('p').textContent.trim() === 'Waiting to be sorted · 1' && "
            + section + "?.querySelector('li span').textContent === " + quote(body) + " && "
            + QUICK_STORE + ".length === 1 && " + QUICK_STORE + "[0].id === " + quote(id));
    }

    private void setBeta(boolean enabled) throws Exception {
        if (!test.truth(exists(TODAY))) tap(NAV + "a[href='#/']");
        tap(ACTIONS + "a[href='#/settings']");
        tap("a[href='#/settings?section=advanced']");
        await("read original Beta switch", BETA_STATE + " === " + !enabled);
        tap(BETA, "Beta testing");
        await("visible Beta switch changed", BETA_STATE + " === " + enabled);
        tap(NAV + "a[href='#/']");
        await("expected Capture affordance on Today", exists(TODAY) + " && "
            + exists(CAPTURE + "[aria-haspopup='" + (enabled ? "menu" : "dialog") + "']"));
    }

    private void openQuick() throws Exception {
        tap(CAPTURE);
        tap(ADD_MENU, "Quick capture");
        dialog("Quick capture");
        await("visible Quick Capture text control", target(QUICK_TEXT, null) + " !== undefined");
    }

    private void disabledSave() {
        await("visible Save disabled before any explicit input", target(SHEET_BUTTON, "Save") + "?.disabled === true");
    }

    private void reload() throws Exception {
        require(test.truth("window.nativeWorkflowBeforeReload = true"), "Could not mark the old document");
        test.runOnMainSync(() -> activity.getBridge().getWebView().reload());
        await("fresh bundled document after native WebView reload",
            "window.nativeWorkflowBeforeReload === undefined && document.readyState !== 'loading' && !!document.querySelector('main')");
    }

    private void dialog(String title) {
        await("visible dialog " + title, target(DIALOG + " .v7-sheet-header h2," + DIALOG + " .v7-sheet-header h1", title)
            + " !== undefined");
    }

    private void enter(String selector, String value) throws Exception {
        tap(selector);
        waitForEditor(selector, "");
        type(value);
        await("exact synthetic editor value after one Android input action",
            "document.activeElement.matches(" + quote(selector) + ") && document.activeElement.value === " + quote(value));
        hideIme();
    }

    private void type(String value) throws Exception {
        require(value.matches("[A-Za-z0-9 :.#+-]+"), "Unsupported synthetic input for Android shell text");
        // UiAutomation passes this single encoded token directly to the Android command.
        test.shell("input text " + value.replace(" ", "%s"));
    }

    private void waitForEditor(String selector, String original) {
        waitFor("native and WebView focus on the requested editor", () ->
            test.onMain(() -> activity.hasWindowFocus() && activity.getBridge().getWebView().hasFocus() && imeVisible())
                && test.truthUnchecked("document.hasFocus() && document.activeElement.matches(" + quote(selector)
                    + ") && document.activeElement.value === " + quote(original)));
    }

    private void hideIme() {
        test.runOnMainSync(() -> activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime()));
        waitFor("foreground Android keyboard hidden before the next tap", () -> test.onMain(() -> {
            var decor = activity.getWindow().getDecorView();
            var insets = decor.getRootWindowInsets();
            return decor.hasWindowFocus() && insets != null
                && !insets.isVisible(WindowInsets.Type.ime()) && insets.getInsets(WindowInsets.Type.ime()).bottom == 0;
        }));
    }

    private boolean imeVisible() {
        var insets = activity.getWindow().getDecorView().getRootWindowInsets();
        return insets != null && insets.isVisible(WindowInsets.Type.ime());
    }

    private void tap(String selector) throws Exception { tap(selector, null); }

    private void tap(String selector, String name) throws Exception { tap(selector, name, Touch.REGULAR); }

    private void tap(String selector, String name, Touch touch) throws Exception {
        boolean expectOwnedTouch = touch != Touch.DISABLED_CONTROL;
        String element = target(selector, name);
        String subject = name == null ? selector : name;
        await("find and scroll the visible control " + subject, """
            (() => {
              const node = %s;
              if (!node) return false;
              node.scrollIntoView({block:'center',inline:'nearest',behavior:'instant'});
              return true;
            })()
            """.formatted(element));

        require(test.truth("""
            (() => {
              const target = () => %s;
              const sample = () => {
                const node = target(), v = window.visualViewport;
                if (!node || !v) return null;
                const r = node.getBoundingClientRect();
                return {node, geometry:[r.x,r.y,r.width,r.height,v.width,v.height,v.offsetLeft,v.offsetTop,v.scale].join(',')};
              };
              const observation = {stable:false};
              window.nativeWorkflowFrame = observation;
              let previous = sample(), stableFrames = 0;
              const frame = () => {
                if (window.nativeWorkflowFrame !== observation) return;
                const current = sample();
                stableFrames = current && previous && current.node === previous.node && current.geometry === previous.geometry
                  ? stableFrames + 1 : 0;
                previous = current;
                observation.stable = stableFrames >= 3;
                requestAnimationFrame(frame);
              };
              requestAnimationFrame(frame);
              return true;
            })()
            """.formatted(element)), "Could not observe visible frames for " + subject);
        await("settled visible control and viewport for " + subject, "window.nativeWorkflowFrame?.stable === true");
        test.waitForDrawnWebView(subject);

        String probe = """
            (() => {
              const node = %s, v = window.visualViewport;
              if (!node || !v) return {};
              const r = node.getBoundingClientRect();
              const geometry = {rect:[r.left,r.top,r.right,r.bottom], viewport:[v.width,v.height,v.offsetLeft,v.offsetTop,v.scale],
                layoutWidth:innerWidth,dpr:devicePixelRatio};
              if (!window.nativeWorkflowFrame?.stable || v.offsetLeft !== 0 || v.offsetTop !== 0 || v.scale !== 1) return geometry;
              const left = Math.max(0,r.left), top = Math.max(0,r.top);
              const right = Math.min(v.width,r.right), bottom = Math.min(v.height,r.bottom);
              if (right-left < 2 || bottom-top < 2) return geometry;
              for (const fx of [.5,.25,.75]) for (const fy of [.5,.25,.75]) {
                const x = left+(right-left)*fx, y = top+(bottom-top)*fy;
                const hit = document.elementFromPoint(x,y);
                if (%s && !node.contains(hit)) continue;
                window.nativeWorkflowTouch?.abort();
                window.nativeWorkflowTouch = new AbortController();
                window.nativeWorkflowTouchEvents = {};
                window.nativeWorkflowStateAfterTap = () => {
                  const underPoint = document.elementFromPoint(x,y);
                  return {route:location.hash, visibleDialogs:[...document.querySelectorAll('dialog[open]')]
                    .map(dialog => document.getElementById(dialog.getAttribute('aria-labelledby'))?.textContent),
                    hit:underPoint?.tagName, hitOwned:node.contains(underPoint), connected:node.isConnected,
                    disabled:node.disabled, checked:node.getAttribute('aria-checked'), active:document.activeElement?.tagName};
                };
                for (const kind of ['pointerdown','pointerup','click']) {
                  document.addEventListener(kind, event => {
                    window.nativeWorkflowTouchEvents[kind] = {owned:node.contains(event.target), trusted:event.isTrusted,
                      type:event.pointerType,tag:event.target.tagName, control:event.target.closest('button,a,input,label,textarea')?.tagName,
                      point:[event.clientX,event.clientY]};
                  }, {capture:true,signal:window.nativeWorkflowTouch.signal});
                }
                return {...geometry, point:[x,y], hit:hit?.tagName};
              }
              return geometry;
            })()
            """.formatted(element, expectOwnedTouch);
        var measurement = new JSONObject[1];
        var screen = new AppearanceInstrumentation.WebGeometry[1];
        var point = new Point[1];
        String before = null;
        String injection = null;
        try {
            waitFor("owned hit point within the visible WebView for " + subject, () -> {
                try {
                    var sample = new JSONObject(test.evaluate(probe));
                    measurement[0] = sample;
                    var area = test.visibleWebView();
                    var previousArea = screen[0];
                    screen[0] = area;
                    if (area == null || !area.equals(previousArea) || !sample.has("point")) return false;
                    var hit = sample.getJSONArray("point");
                    double scale = sample.getDouble("dpr");
                    int x = (int) Math.round(area.x() + hit.getDouble(0) * scale);
                    int y = (int) Math.round(area.y() + hit.getDouble(1) * scale);
                    if (Math.abs(sample.getDouble("layoutWidth") * scale - area.width()) > 3 || !area.visible().contains(x, y)) {
                        return false;
                    }
                    point[0] = new Point(x, y);
                    return true;
                } catch (Exception failure) {
                    throw new AssertionError("Could not measure " + subject, failure);
                }
            });
            before = test.evaluate("window.nativeWorkflowStateAfterTap?.()");
            if (touch == Touch.SYNCHRONIZED) {
                // Inject a single finger gesture through Android's window dispatcher after the IME transition.
                dispatchFingerTap(point[0]);
                injection = "one synchronous Android finger gesture";
            } else {
                injection = test.shell("input touchscreen tap " + point[0].x + " " + point[0].y);
            }
            if (expectOwnedTouch) {
                await("trusted native touch reached " + subject, """
                    (() => {
                      const event = window.nativeWorkflowTouchEvents?.pointerdown;
                      return event?.owned === true && event.trusted && event.type === 'touch';
                    })()
                    """);
            }
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + " WebView=" + screen[0] + " geometry=" + measurement[0]
                + " pixels=" + point[0] + " before=" + before + " input=" + injection
                + " events=" + test.evaluate("window.nativeWorkflowTouchEvents")
                + " after=" + test.evaluate("window.nativeWorkflowStateAfterTap?.()")
                + " Android=" + androidTouchState(), failure);
        } finally {
            test.evaluate("""
                window.nativeWorkflowTouch?.abort();
                delete window.nativeWorkflowFrame;
                delete window.nativeWorkflowTouchEvents;
                delete window.nativeWorkflowStateAfterTap;
                """);
        }
    }

    private String androidTouchState() throws Exception {
        String insets = test.onMain(() -> {
            var decor = activity.getWindow().getDecorView();
            var view = activity.getBridge().getWebView();
            var root = decor.getRootWindowInsets();
            return "windowFocus=" + decor.hasWindowFocus() + ", webViewFocus=" + view.hasFocus()
                + ", imeVisible=" + (root != null && root.isVisible(WindowInsets.Type.ime()))
                + ", imeBottom=" + (root == null ? -1 : root.getInsets(WindowInsets.Type.ime()).bottom);
        });
        var state = new StringBuilder(insets);
        for (String line : test.shell("dumpsys window windows").split("\R")) {
            String detail = line.trim();
            if (detail.startsWith("mCurrentFocus=") || detail.startsWith("mImeInputTarget=")
                || detail.startsWith("mImeLayeringTarget=") || detail.startsWith("mImeControlTarget=")) {
                state.append(", ").append(detail);
            }
        }
        return state.toString();
    }

    private void dispatchFingerTap(Point point) {
        var finger = new MotionEvent.PointerProperties();
        finger.id = 0;
        finger.toolType = MotionEvent.TOOL_TYPE_FINGER;
        var coords = new MotionEvent.PointerCoords();
        coords.x = point.x;
        coords.y = point.y;
        coords.pressure = 1;
        coords.size = 1;
        long downTime = SystemClock.uptimeMillis();
        for (int action : new int[] { MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP }) {
            var event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
                new MotionEvent.PointerProperties[] {finger}, new MotionEvent.PointerCoords[] {coords},
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                require(test.getUiAutomation().injectInputEvent(event, true), "Android refused the touchscreen event " + action);
            } finally {
                event.recycle();
            }
            if (action == MotionEvent.ACTION_DOWN) {
                SystemClock.sleep(50);
                coords.pressure = 0;
            }
        }
    }

    private static String target(String selector, String name) {
        return "Array.from(document.querySelectorAll(" + quote(selector) + ")).find(node => "
            + "node.getClientRects().length && getComputedStyle(node).visibility === 'visible' && !node.closest('[inert]')"
            + (name == null ? "" : " && node.textContent.trim() === " + quote(name)) + ")";
    }

    private static String exists(String selector) {
        return "!!document.querySelector(" + quote(selector) + ")";
    }

    private static String snapshot(String key, String empty) {
        return "JSON.parse(sessionStorage.getItem(" + quote(key) + ") ?? " + quote(empty) + ")";
    }

    private static String quote(String value) { return JSONObject.quote(value); }

    private String string(String expression) throws Exception {
        return new JSONArray("[" + test.evaluate(expression) + "]").getString(0);
    }

    private void check(String label, String assertion) throws Exception { require(test.truth(assertion), label); }

    private void await(String label, String assertion) { waitFor(label, () -> test.truthUnchecked(assertion)); }
}
