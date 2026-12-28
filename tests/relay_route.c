#include <assert.h>
#include <string.h>
#include "hev-config.h"

#define CORE "socks5:\n  address: 127.0.0.1\n  port: 29100\n  username: core\n  password: test\n"
#define TOKEN "0123456789abcdef0123456789abcdef0123456789abcdef"
#define RELAY "http-relay:\n  port: 29101\n  token: '" TOKEN "'\n"
static int load(const char *text) {
    return hev_config_init_from_str((const unsigned char *)text, strlen(text));
}
int main(void) {
    assert(load(CORE RELAY) == 0);
    HevConfigServer *app = hev_config_get_socks5_server();
    HevConfigServer *web = hev_config_get_session_server(80);
    assert(web != app && web->port == 29101);
    assert(!strcmp(web->addr, "127.0.0.1") && !strcmp(web->pass, TOKEN));
    assert(!strcmp(web->user, "relay") && !strcmp(app->user, "core"));
    assert(app->port == 29100 && !strcmp(app->pass, "test"));
    assert(hev_config_get_session_server(443) == app);
    assert(hev_config_get_session_server(5222) == app);
    assert(hev_config_get_session_server(0) == app);
    assert(load(CORE) == 0);
    assert(hev_config_get_session_server(80) == app);
    assert(load(CORE "http-relay:\n  port: 29101\n") < 0);
    assert(load(CORE "http-relay:\n  port: 70000\n  token: '" TOKEN "'\n") < 0);
}
