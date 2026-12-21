package me.kavin.piped.utils;


import me.kavin.piped.consts.Constants;

import static me.kavin.piped.utils.RequestUtils.sendGetJson;

public class RydHelper {
    private static final String DIRECT_RYD_URL = "https://returnyoutubedislikeapi.com/votes?videoId=";

    public static double getDislikeRating(String videoId) throws Exception {

        if (Constants.DISABLE_RYD)
            return -1;

        try {
            double rating = sendGetJson(Constants.RYD_PROXY_URL + "/votes/" + videoId)
                    .thenApply(tree -> tree.path("rating").asDouble(-1))
                    .get();
            if (rating >= 0) {
                return rating;
            }
        } catch (Exception ignored) {
        }

        return sendGetJson(DIRECT_RYD_URL + URLUtils.silentEncode(videoId))
                .thenApply(tree -> tree.path("rating").asDouble(-1))
                .get();
    }
}
