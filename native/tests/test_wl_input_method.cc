// A Wayland input method (Fcitx5) serving a Linux app's text field (#649, #734): the app's zwp_text_input_v3 and the
// input method's zwp_input_method_v2, keyboard grab and zwp_virtual_keyboard_v1, each a client of its own on the
// same compositor, as in the container.
#include <sys/mman.h>
#include <unistd.h>

#include <cstring>
#include <string>
#include <vector>

#include "input-method-unstable-v2-client-protocol.h"
#include "tests/check.hh"
#include "tests/harness.hh"
#include "text-input-unstable-v3-client-protocol.h"
#include "virtual-keyboard-unstable-v1-client-protocol.h"
#include "wl/seat.h"

using namespace test;

namespace {

// The globals the harness does not bind.
struct Extra {
    zwp_text_input_manager_v3* textInputs = nullptr;
    zwp_input_method_manager_v2* inputMethods = nullptr;
    zwp_virtual_keyboard_manager_v1* virtualKeyboards = nullptr;
};

void onExtraGlobal(void* data, wl_registry* registry, uint32_t name, const char* interface, uint32_t) {
    auto* e = static_cast<Extra*>(data);
    const std::string i = interface;
    if (i == zwp_text_input_manager_v3_interface.name) {
        e->textInputs = static_cast<zwp_text_input_manager_v3*>(
                wl_registry_bind(registry, name, &zwp_text_input_manager_v3_interface, 1));
    } else if (i == zwp_input_method_manager_v2_interface.name) {
        e->inputMethods = static_cast<zwp_input_method_manager_v2*>(
                wl_registry_bind(registry, name, &zwp_input_method_manager_v2_interface, 1));
    } else if (i == zwp_virtual_keyboard_manager_v1_interface.name) {
        e->virtualKeyboards = static_cast<zwp_virtual_keyboard_manager_v1*>(
                wl_registry_bind(registry, name, &zwp_virtual_keyboard_manager_v1_interface, 1));
    }
}
void onExtraGlobalRemove(void*, wl_registry*, uint32_t) {}
const wl_registry_listener kExtraRegistry = {onExtraGlobal, onExtraGlobalRemove};

// What the app's text input got.
struct AppText {
    wl_surface* entered = nullptr;
    std::vector<std::string> commits;
    std::string preedit;
    uint32_t doneCount = 0;
};

void tiEnter(void* d, zwp_text_input_v3*, wl_surface* s) { static_cast<AppText*>(d)->entered = s; }
void tiLeave(void* d, zwp_text_input_v3*, wl_surface*) { static_cast<AppText*>(d)->entered = nullptr; }
void tiPreedit(void* d, zwp_text_input_v3*, const char* text, int32_t, int32_t) {
    static_cast<AppText*>(d)->preedit = text ? text : "";
}
void tiCommit(void* d, zwp_text_input_v3*, const char* text) {
    static_cast<AppText*>(d)->commits.push_back(text ? text : "");
}
void tiDelete(void*, zwp_text_input_v3*, uint32_t, uint32_t) {}
void tiDone(void* d, zwp_text_input_v3*, uint32_t) { static_cast<AppText*>(d)->doneCount++; }
void tiAction(void*, zwp_text_input_v3*, uint32_t, uint32_t) {}
void tiLanguage(void*, zwp_text_input_v3*, const char*) {}
void tiPreeditHint(void*, zwp_text_input_v3*, uint32_t, uint32_t, uint32_t) {}
const zwp_text_input_v3_listener kTextInput = {tiEnter, tiLeave, tiPreedit,
                                               tiCommit, tiDelete, tiDone, tiAction, tiLanguage, tiPreeditHint};

// What the input method got.
struct Method {
    int activates = 0;
    int deactivates = 0;
    uint32_t doneCount = 0;
    bool isUnavailable = false;
    std::vector<std::string> keys;  // from the keyboard grab: "key <code> <state>"
    int keymaps = 0;
};

void imActivate(void* d, zwp_input_method_v2*) { static_cast<Method*>(d)->activates++; }
void imDeactivate(void* d, zwp_input_method_v2*) { static_cast<Method*>(d)->deactivates++; }
void imSurrounding(void*, zwp_input_method_v2*, const char*, uint32_t, uint32_t) {}
void imCause(void*, zwp_input_method_v2*, uint32_t) {}
void imContentType(void*, zwp_input_method_v2*, uint32_t, uint32_t) {}
void imDone(void* d, zwp_input_method_v2*) { static_cast<Method*>(d)->doneCount++; }
void imUnavailable(void* d, zwp_input_method_v2*) { static_cast<Method*>(d)->isUnavailable = true; }
const zwp_input_method_v2_listener kMethod = {imActivate,    imDeactivate, imSurrounding, imCause,
                                              imContentType, imDone,       imUnavailable};

void grabKeymap(void* d, zwp_input_method_keyboard_grab_v2*, uint32_t, int32_t fd, uint32_t) {
    static_cast<Method*>(d)->keymaps++;
    close(fd);
}
void grabKey(void* d, zwp_input_method_keyboard_grab_v2*, uint32_t, uint32_t, uint32_t key, uint32_t state) {
    static_cast<Method*>(d)->keys.push_back("key " + std::to_string(key) + " " + std::to_string(state));
}
void grabModifiers(void*, zwp_input_method_keyboard_grab_v2*, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t) {}
void grabRepeat(void*, zwp_input_method_keyboard_grab_v2*, int32_t, int32_t) {}
const zwp_input_method_keyboard_grab_v2_listener kGrab = {grabKeymap, grabKey, grabModifiers, grabRepeat};

struct Fixture {
    FakeScene scene;
    pcwl::Server server;
    TestClient app;
    TestClient ime;
    ClientWindow* window = nullptr;
    pcwl::WindowId id = 0;
    Extra appExtra, imeExtra;
    zwp_text_input_v3* textInput = nullptr;
    AppText text;
    zwp_input_method_v2* method = nullptr;
    Method got;

    Fixture() : server(scene, pcwl::ServerConfig{}), app(server), ime(server) {
        app.keyboard();
        window = app.createToplevel();
        app.show(window, 400, 300);
        id = lastWindow(scene);
        server.attachWindow(id, 800, 600);
        bind(app, appExtra);
        bind(ime, imeExtra);
        textInput = zwp_text_input_manager_v3_get_text_input(appExtra.textInputs, app.seat);
        zwp_text_input_v3_add_listener(textInput, &kTextInput, &text);
        sync();
    }

    static void bind(TestClient& client, Extra& extra) {
        wl_registry* registry = wl_display_get_registry(client.display);
        wl_registry_add_listener(registry, &kExtraRegistry, &extra);
        client.roundtrip();
    }

    void sync() {
        for (int i = 0; i < 3; i++) {
            app.roundtrip();
            ime.roundtrip();
        }
    }

    // Fcitx5 starting: its input method on the seat.
    void startInputMethod() {
        method = zwp_input_method_manager_v2_get_input_method(imeExtra.inputMethods, ime.seat);
        zwp_input_method_v2_add_listener(method, &kMethod, &got);
        sync();
    }

    // The app's field gets the focus and is enabled, as GTK does when a text entry takes the focus.
    void focusField() {
        server.setWindowFocus(id, true);
        sync();
        zwp_text_input_v3_enable(textInput);
        zwp_text_input_v3_set_content_type(textInput, 0, 0);
        zwp_text_input_v3_commit(textInput);
        sync();
    }
};

int makeKeymapFd(const char* text, uint32_t& size) {
    size = uint32_t(std::strlen(text) + 1);
    char path[] = "/tmp/pcwl-keymap-XXXXXX";
    int fd = mkstemp(path);
    unlink(path);
    if (write(fd, text, size) != ssize_t(size)) return -1;
    return fd;
}

}  // namespace

static void theProtocolsFcitx5NeedsAreOffered() {
    Fixture f;
    CHECK(f.imeExtra.textInputs != nullptr);
    CHECK(f.imeExtra.inputMethods != nullptr);
    CHECK(f.imeExtra.virtualKeyboards != nullptr);
}

static void anEnabledFieldActivatesTheInputMethod() {
    Fixture f;
    f.startInputMethod();
    f.focusField();
    CHECK(f.text.entered == f.window->surface);
    CHECK_EQ(f.got.activates, 1);
    CHECK(f.got.doneCount >= 1u);
    CHECK(!f.got.isUnavailable);
}

static void anInputMethodStartedLaterTakesTheFieldAtOnce() {
    Fixture f;
    f.focusField();
    f.startInputMethod();
    CHECK_EQ(f.got.activates, 1);
}

static void whatTheInputMethodCommitsReachesTheApp() {
    Fixture f;
    f.startInputMethod();
    f.focusField();
    zwp_input_method_v2_set_preedit_string(f.method, "vie", 3, 3);
    zwp_input_method_v2_commit(f.method, f.got.doneCount);
    f.sync();
    CHECK_EQ(f.text.preedit, std::string("vie"));
    zwp_input_method_v2_commit_string(f.method, "việt");
    zwp_input_method_v2_commit(f.method, f.got.doneCount);
    f.sync();
    CHECK_EQ(f.text.commits.size(), size_t(1));
    CHECK_EQ(f.text.commits.back(), std::string("việt"));
}

static void theKeyboardGrabTakesTheKeysFromTheApp() {
    Fixture f;
    f.startInputMethod();
    f.focusField();
    zwp_input_method_keyboard_grab_v2* grab = zwp_input_method_v2_grab_keyboard(f.method);
    zwp_input_method_keyboard_grab_v2_add_listener(grab, &kGrab, &f.got);
    f.sync();
    CHECK(f.got.keymaps >= 1);
    f.server.seat().key(f.id, 30, true, 1);
    f.server.seat().key(f.id, 30, false, 2);
    f.sync();
    CHECK_EQ(f.got.keys.size(), size_t(2));
    for (const auto& e : f.app.events.log) CHECK(e != "key 30 1");
}

static void keysTheInputMethodDoesNotComposeComeBackToTheApp() {
    Fixture f;
    f.startInputMethod();
    f.focusField();
    zwp_virtual_keyboard_v1* keyboard =
            zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(f.imeExtra.virtualKeyboards, f.ime.seat);
    uint32_t size = 0;
    int fd = makeKeymapFd("xkb_keymap { xkb_keycodes \"pc\" { minimum = 8; maximum = 255; <AE01> = 10; }; "
                          "xkb_types \"pc\" { include \"complete\" }; xkb_compatibility \"pc\" { include \"complete\" }; "
                          "xkb_symbols \"pc\" { key <AE01> { [ 1, exclam ] }; }; };",
                          size);
    CHECK(fd >= 0);
    zwp_virtual_keyboard_v1_keymap(keyboard, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, size);
    close(fd);
    zwp_virtual_keyboard_v1_key(keyboard, 5, 2, WL_KEYBOARD_KEY_STATE_PRESSED);
    zwp_virtual_keyboard_v1_key(keyboard, 6, 2, WL_KEYBOARD_KEY_STATE_RELEASED);
    f.sync();
    bool isPressed = false, isReleased = false;
    for (const auto& e : f.app.events.log) {
        isPressed = isPressed || e == "key 2 1";
        isReleased = isReleased || e == "key 2 0";
    }
    CHECK(isPressed);
    CHECK(isReleased);
}

static void aSecondInputMethodIsUnavailable() {
    Fixture f;
    f.startInputMethod();
    Method second;
    zwp_input_method_v2* other = zwp_input_method_manager_v2_get_input_method(f.imeExtra.inputMethods, f.ime.seat);
    zwp_input_method_v2_add_listener(other, &kMethod, &second);
    f.sync();
    CHECK(second.isUnavailable);
}

int main() {
    RUN(theProtocolsFcitx5NeedsAreOffered);
    RUN(anEnabledFieldActivatesTheInputMethod);
    RUN(anInputMethodStartedLaterTakesTheFieldAtOnce);
    RUN(whatTheInputMethodCommitsReachesTheApp);
    RUN(theKeyboardGrabTakesTheKeysFromTheApp);
    RUN(keysTheInputMethodDoesNotComposeComeBackToTheApp);
    RUN(aSecondInputMethodIsUnavailable);
    return CHECK_DONE();
}
