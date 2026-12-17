"""Check the packaged manifest of each ABI split."""
import sys
import xml.etree.ElementTree as ET

manifest = ET.parse(sys.stdin)
name = '{http://schemas.android.com/apk/res/android}'
app = manifest.find('application')


def entries(category):
    return [node for node in app for f in node.findall('intent-filter')
            if f.find(f"action[@{name}name='android.intent.action.MAIN']") is not None
            and f.find(f"category[@{name}name='{category}']") is not None]


assert manifest.getroot().get('package') == 'io.github.suzukinatsume.esimh4probe'
launcher, = entries('android.intent.category.LAUNCHER')
settings, = entries('de.robv.android.xposed.category.MODULE_SETTINGS')
assert launcher.tag == 'activity-alias' and settings.tag == 'activity'
assert launcher.get(name + 'name') == manifest.getroot().get('package') + '.Launcher'
assert launcher.get(name + 'targetActivity') == settings.get(name + 'name')
for entry in (launcher, settings):
    assert entry.get(name + 'exported') == 'true'
    assert entry.get(name + 'enabled', 'true') == 'true'
