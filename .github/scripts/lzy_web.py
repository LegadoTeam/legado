import datetime
import os
import sys
import time

import requests

MAX_ATTEMPTS = 3
# 慢速线路单包曾耗时近 18 分钟。所有尝试共享预算，避免逐次重置。
UPLOAD_BUDGET_SECONDS = 30 * 60

# Cookie 中 phpdisk_info 的值
cookie_phpdisk_info = os.environ.get('phpdisk_info', '').strip()
# Cookie 中 ylogin 的值
cookie_ylogin = os.environ.get('ylogin', '').strip()

# 请求头
headers = {
    'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/89.0.4389.72 Safari/537.36 Edg/89.0.774.45',
    'Accept-Language': 'zh-CN,zh;q=0.9',
    'Referer': 'https://accounts.woozooo.com/accounts.php?action=login&ref=pc.woozooo.com'
}

# 小饼干
cookie = {
    'ylogin': cookie_ylogin,
    'phpdisk_info': cookie_phpdisk_info
}


# 日志打印
def log(msg):
    china_time = datetime.datetime.now(
        datetime.timezone(datetime.timedelta(hours=8))
    )
    print(f"[{china_time.strftime('%Y.%m.%d %H:%M:%S')}] {msg}", flush=True)


# 检查是否已登录
def login_by_cookie():
    url_account = "https://pc.woozooo.com/mydisk.php?item=files&action=index&u=" + cookie_ylogin
    if not cookie['phpdisk_info']:
        log('ERROR: 请指定 Cookie 中 phpdisk_info 的值！')
        return False
    if not cookie['ylogin']:
        log('ERROR: 请指定 Cookie 中 ylogin 的值！')
        return False
    try:
        res = requests.get(
            url_account,
            headers=headers,
            cookies=cookie,
            allow_redirects=False,
            timeout=30,
            verify=True,
        )
    except requests.RequestException as exc:
        log(f'ERROR: 登录检查失败 ({type(exc).__name__})')
        return False
    location = res.headers.get('Location', '')
    if res.status_code >= 300 or 'accounts.woozooo.com' in location or '网盘用户登录' in res.text:
        log(f'ERROR: 登录失败,请更新Cookie (HTTP {res.status_code})')
        return False
    else:
        log('登录成功')
        return True


# 上传文件
def upload_file(file_dir, folder_id):
    file_name = os.path.basename(file_dir)
    url_upload = "https://pc.woozooo.com/html5up.php"
    headers['Referer'] = f'https://pc.woozooo.com/mydisk.php?item=files&action=index&u={cookie_ylogin}'
    post_data = {
        'task': '1',
        'vie': '2',
        've': '2',
        'id': 'WU_FILE_2',
        "name": file_name,
        "folder_id_bb_n": folder_id,
    }
    start = time.monotonic()
    for attempt in range(1, MAX_ATTEMPTS + 1):
        remaining = UPLOAD_BUDGET_SECONDS - (time.monotonic() - start)
        if remaining <= 0:
            break
        log(f'{file_name} 第 {attempt}/{MAX_ATTEMPTS} 次上传，剩余 {remaining:.0f} 秒')
        try:
            with open(file_dir, "rb") as upload_stream:
                files = {
                    'upload_file': (file_name, upload_stream, 'application/octet-stream')
                }
                response = requests.post(
                    url_upload,
                    data=post_data,
                    files=files,
                    headers=headers,
                    cookies=cookie,
                    # requests 限制单次网络等待，工作流另设整个上传步骤的时限。
                    timeout=remaining,
                )
            status = response.status_code
            log(f'{file_name} HTTP {status}，累计耗时 {time.monotonic() - start:.0f} 秒')
            if 400 <= status < 500 and status not in (408, 429):
                log(f'ERROR: {file_name} 上传被拒绝 (HTTP {status})')
                return False
            response.raise_for_status()
            res = response.json()
            zt = res.get('zt') if isinstance(res, dict) else None
            if zt == 1:
                log(f'{file_name} 上传成功 (zt=1)')
                return True
            log(f'蓝奏上传未确认成功，zt={zt if isinstance(zt, int) else "未知"}')
        except (requests.RequestException, ValueError) as exc:
            log(f'第 {attempt} 次上传失败 ({type(exc).__name__})')
        except OSError as exc:
            log(f'ERROR: 文件读取失败 ({type(exc).__name__})')
            return False
        delay = 2 ** attempt
        if attempt == MAX_ATTEMPTS or time.monotonic() - start + delay >= UPLOAD_BUDGET_SECONDS:
            break
        time.sleep(delay)
    log(f'ERROR: {file_name} 上传失败，累计耗时 {time.monotonic() - start:.0f} 秒')
    return False


# 上传文件夹内的文件
def upload_folder(folder_dir, folder_id):
    file_list = sorted(
        (
            os.path.join(root, file)
            for root, _, files in os.walk(folder_dir)
            for file in files
        ),
        reverse=True,
    )
    if not file_list:
        log('ERROR: 上传目录中没有文件')
        return False
    success = True
    for file in file_list:
        success = upload_file(file, folder_id) and success
    return success


# 上传
def upload(dir, folder_id):
    if not dir or not os.path.exists(dir):
        log('ERROR: 请指定有效的上传文件路径')
        return False
    if not folder_id:
        log('ERROR: 请指定蓝奏云的文件夹id')
        return False
    if os.path.isfile(dir):
        return upload_file(dir, str(folder_id))
    return upload_folder(dir, str(folder_id))


def main(argv):
    if len(argv) != 2:
        log('ERROR: 参数错误,请以这种格式重新尝试\npython lzy_web.py 需上传的路径 蓝奏云文件夹id')
        return 2
    if not login_by_cookie():
        return 1
    return 0 if upload(argv[0], argv[1]) else 1


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
