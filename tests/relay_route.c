#include <assert.h>
#include <string.h>
#include "hev-config.h"

#define CORE "socks5:\n  address: 127.0.0.1\n  port: 29100\n  username: core\n  password: test\n"
static int load(const char *text) {
    return hev_config_init_from_str((const unsigned char *)text, strlen(text));
}
int main(void) {
    assert(load(CORE "direct-domains: 'ir,digikala.com'\n") == 0);
    assert(hev_config_is_direct_domain("BANK.ir."));
    assert(hev_config_is_direct_domain("cdn.digikala.com"));
    assert(hev_config_is_direct_domain("digikala.com"));
    assert(!hev_config_is_direct_domain("notdigikala.com"));
    assert(!hev_config_is_direct_domain("bank.ir.example.com"));
    assert(!hev_config_is_direct_domain("chair"));
    assert(load(CORE) == 0);
    assert(!hev_config_is_direct_domain("bank.ir"));
}
