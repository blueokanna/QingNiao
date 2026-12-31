"""Build the launcher assets and export Android's notification mask as SVG and PNG."""
import json
import xml.etree.ElementTree as ET
from pathlib import Path
import pymupdf

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / 'android/app/src/main/res'
SOURCE = ROOT / 'assets/branding'
ANDROID = 'http://schemas.android.com/apk/res/android'
ET.register_namespace('android', ANDROID)


def attr(key):
    return f'{{{ANDROID}}}{key}'


def vector(paths):
    root = ET.Element('vector', {attr('width'): '108dp', attr('height'): '108dp',
        attr('viewportWidth'): '108', attr('viewportHeight'): '108'})
    for color, path in paths:
        ET.SubElement(root, 'path', {attr('fillColor'): color, attr('pathData'): path})
    ET.indent(root, space='    ')
    return ET.tostring(root, encoding='utf-8', xml_declaration=True) + b'\n'


def render(svg, size, *, alpha=False):
    with pymupdf.open(stream=svg.encode(), filetype='svg') as document:
        with pymupdf.open('pdf', document.convert_to_pdf()) as pdf:
            page = pdf[0]
            scale = size / page.rect.width
            return page.get_pixmap(matrix=pymupdf.Matrix(scale, scale), alpha=alpha).tobytes('png')


def export_notification():
    icon = ET.parse(RES / 'drawable/ic_stat_message.xml').getroot()
    mask, = icon.findall('path')
    if mask.get(attr('fillType')) != 'evenOdd':
        raise ValueError('The bird mask needs even-odd cutouts for the eye and wing')
    width, height = (icon.attrib[attr('viewport' + side)] for side in ('Width', 'Height'))
    svg = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" width="24" height="24">\n'
           '  <title>青鸟 · Qingniao</title>\n'
           f'  <path fill="currentColor" fill-rule="evenodd" d="{mask.attrib[attr("pathData")]}"/>\n'
           '</svg>\n')
    (SOURCE / 'qingniao_notification.svg').write_bytes(svg.encode('utf-8'))
    # The SVG inherits its host's tint. Export a solid white mask for Android.
    png = render(svg.replace('currentColor', '#FFFFFF'), 512, alpha=True)
    (SOURCE / 'qingniao_notification_512.png').write_bytes(png)


def main():
    geometry = json.loads((SOURCE / 'launcher_geometry.json').read_text(encoding='utf-8'))
    for name in ('bird', 'leaf', 'chat'):
        icon = geometry[name]
        base = 'ic_launcher' + ('' if name == 'bird' else f'_{name}')
        foreground = 'ic_qingniao_foreground' if name == 'bird' else f'{base}_foreground'
        (RES / f'drawable/{foreground}.xml').write_bytes(vector(icon['paths']))
        (RES / f'drawable/{base}_monochrome.xml').write_bytes(vector([['#FFFFFF', icon['monochrome']]]))
        adaptive = ET.Element('adaptive-icon')
        for tag, value in [('background', '@color/launcher_background'), ('foreground', f'@drawable/{foreground}'),
                           ('monochrome', f'@drawable/{base}_monochrome')]:
            ET.SubElement(adaptive, tag, {attr('drawable'): value})
        ET.indent(adaptive, space='    ')
        (RES / 'mipmap-anydpi-v33').mkdir(exist_ok=True)
        (RES / f'mipmap-anydpi-v33/{base}.xml').write_bytes(ET.tostring(adaptive, encoding='utf-8', xml_declaration=True))
        adaptive.remove(adaptive.find('monochrome'))
        (RES / f'mipmap-anydpi-v26/{base}.xml').write_bytes(ET.tostring(adaptive, encoding='utf-8', xml_declaration=True))
        paths = ''.join(f'<path fill="{color}" d="{path}"/>' for color, path in icon['paths'])
        svg = f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" width="108" height="108"><path fill="{geometry["background"]}" d="M0,0H108V108H0Z"/>{paths}</svg>'
        (SOURCE / f'qingniao_{name}.svg').write_text(svg, encoding='utf-8')
        for density, size in [('mdpi',48), ('hdpi',72), ('xhdpi',96), ('xxhdpi',144), ('xxxhdpi',192)]:
            (RES / f'mipmap-{density}/{base}.png').write_bytes(render(svg, size))
        (SOURCE / f'qingniao_{name}_512.png').write_bytes(render(svg, 512))
    colors = RES / 'values/colors.xml'
    tree = ET.parse(colors)
    tree.find("color[@name='launcher_background']").text = geometry['background']
    tree.write(colors, encoding='utf-8', xml_declaration=True)
    export_notification()
    print('Generated three adaptive icons, monochrome layers, five raster densities and the notification mask.')


if __name__ == '__main__':
    main()
