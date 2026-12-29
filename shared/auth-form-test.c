/* Exercise the static XML parser with each app's OpenConnect patches. */
#include "auth.c"
#include <assert.h>

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static struct oc_form_opt *expect(struct oc_form_opt *opt, int type, const char *name)
{
    assert(opt && opt->type == type && opt->name && !strcmp(opt->name, name));
    return opt->next;
}

int main(void)
{
    struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    struct oc_auth_form *form = NULL;
    assert(vpn);

    char mixed[] =
        "<config-auth><auth id='main'><form>"
        "<select name='group_list'><option>A</option><option selected='true'>B</option></select>"
        "<input type='reset'/><input type='text' name='username'/>"
        "<select name='region'><option>West</option></select>"
        "<input type='hidden' name='state' value='keep'/>"
        "<select name='empty'/><input type='password' name='password'/>"
        "<select name='team'><option>Blue</option></select>"
        "</form></auth></config-auth>";
    int result = parse_xml_response(vpn, mixed, &form, NULL);
    assert(!result && form);
    struct oc_form_opt *opt = expect(form->opts, OC_FORM_OPT_SELECT, "team");
    opt = expect(opt, OC_FORM_OPT_SELECT, "region");
    assert(form->authgroup_opt && &form->authgroup_opt->form == opt && form->authgroup_selection == 1);
    opt = expect(opt, OC_FORM_OPT_SELECT, "group_list");
    opt = expect(opt, OC_FORM_OPT_TEXT, "username");
    assert(opt && opt->_value && !strcmp(opt->_value, "keep"));
    opt = expect(opt, OC_FORM_OPT_HIDDEN, "state");
    opt = expect(opt, OC_FORM_OPT_PASSWORD, "password");
    assert(!opt);

    /* A new reply replaces the old form. Sibling forms in one reply share a list. */
    char empty[] = "<auth id='main'><form/></auth>";
    result = parse_xml_response(vpn, empty, &form, NULL);
    assert(!result && form && !form->opts);

    char multiple[] =
        "<auth id='main'><form><input type='text' name='first'/></form>"
        "<form><select name='group'><option>A</option></select>"
        "<input type='hidden' name='second'/><input type='text' name='third'/></form></auth>";
    result = parse_xml_response(vpn, multiple, &form, NULL);
    assert(!result && form);
    opt = expect(form->opts, OC_FORM_OPT_SELECT, "group");
    opt = expect(opt, OC_FORM_OPT_TEXT, "first");
    opt = expect(opt, OC_FORM_OPT_HIDDEN, "second");
    opt = expect(opt, OC_FORM_OPT_TEXT, "third");
    assert(!opt);

    free_auth_form(form);
    openconnect_vpninfo_free(vpn);
    puts("Auth forms: selects prepend and inputs stay in order");
    return 0;
}
