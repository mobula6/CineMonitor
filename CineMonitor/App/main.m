#import <UIKit/UIKit.h>
#import <errno.h>
#import <fcntl.h>
#import <unistd.h>
#import "AppDelegate.h"

static void CMSanitizeStdioDescriptors(void) {
    int nullFD = -1;
    for (int fd = 0; fd <= 2; fd++) {
        if (fcntl(fd, F_GETFL) == -1 && errno == EBADF) {
            if (nullFD < 0) {
                nullFD = open("/dev/null", O_RDWR);
            }
            if (nullFD >= 0 && nullFD != fd) {
                dup2(nullFD, fd);
            }
        }
    }
    if (nullFD > 2) {
        close(nullFD);
    }
}

int main(int argc, char *argv[]) {
    CMSanitizeStdioDescriptors();
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass([AppDelegate class]));
    }
}
