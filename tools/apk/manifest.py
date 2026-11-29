"""v18: adds "Open with Pocket Docs" and "Share to Pocket Docs" to the Android app's manifest.
Called by build.sh on the GitHub runner. Usage: python3 manifest.py <AndroidManifest.xml>
- VIEW (Open with), SEND and SEND_MULTIPLE (Share) for the file types the website's share_target accepts
  (manifest.json). VIEW also takes application/octet-stream, because file managers often send .md files like that;
  the page says "can't open" for files it does not know.
- launchMode singleTask: a file sent while the app is open goes to the open app (MainActivity.onNewIntent).
"""
import re
import sys

TYPES = [
    'text/plain', 'text/markdown', 'text/x-markdown', 'application/pdf',
    'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    'application/vnd.oasis.opendocument.text',
    'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    'application/vnd.ms-excel', 'application/vnd.oasis.opendocument.spreadsheet',
    'text/csv', 'text/comma-separated-values', 'application/epub+zip',
]


def intent_filter(action, types):
    lines = ['            <intent-filter>',
             '                <action android:name="android.intent.action.%s" />' % action,
             '                <category android:name="android.intent.category.DEFAULT" />']
    lines += ['                <data android:mimeType="%s" />' % t for t in types]
    lines.append('            </intent-filter>')
    return '\n'.join(lines)


def main(path):
    s = open(path, encoding='utf-8').read()
    if 'android.intent.action.SEND_MULTIPLE' in s:
        print('manifest: already done')
        return
    m = re.search(r'<activity\b[^>]*>', s)
    if not m or 'MainActivity' not in m.group(0):
        sys.exit('manifest: MainActivity not found')
    tag = m.group(0)
    if 'android:launchMode=' in tag:
        new = re.sub(r'android:launchMode="[^"]*"', 'android:launchMode="singleTask"', tag)
    else:
        new = tag.replace('<activity', '<activity android:launchMode="singleTask"', 1)
    s = s[:m.start()] + new + s[m.end():]
    end = s.find('</intent-filter>', m.start())     # after the launcher filter of MainActivity
    if end < 0:
        sys.exit('manifest: launcher intent-filter not found')
    end += len('</intent-filter>')
    block = '\n' + '\n'.join([intent_filter('VIEW', TYPES + ['application/octet-stream']),
                              intent_filter('SEND', TYPES), intent_filter('SEND_MULTIPLE', TYPES)])
    s = s[:end] + block + s[end:]
    open(path, 'w', encoding='utf-8').write(s)
    print('manifest: Open with + Share added, launchMode singleTask')


if __name__ == '__main__':
    main(sys.argv[1])
